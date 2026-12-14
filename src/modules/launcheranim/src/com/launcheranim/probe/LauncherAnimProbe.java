package com.launcheranim.probe;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * va4 (2026-11-04 23:50)
 *
 * A) com.bbk.launcher2 -- 搴旂敤鍐呬笂婊?杩涘悗鍙?
 *    (1) target override (淇濈暀锛涘疄娴嬩腑璺濈鍘熺敓灏辨槸 RECENTS锛屼竴鑸敤涓嶅埌)
 *    (2) finishRecentsAnimation toHome -> false (淇濈暀)
 *    (4) mRecentsAnimationStarted 澶嶄綅 (淇濈暀锛涘疄娴嬩笉鏄厓鍑?
 *    (5) 瑙傛祴 + 鍙厤缃慨澶嶏細鏀跺熬鍚庡叧鎺?WMS 鐨?recents 杈撳叆娑堣垂鑰? *
 *    閰嶇疆 /data/local/tmp/lafix.cfg (姣忔鏀跺熬閲嶆柊璇伙紝鏀瑰畬 force-stop 妗岄潰鍗崇敓鏁?:
 *      diag=1          瑙傛祴鏃ュ織 (榛樿 1)
 *      fix=0|home|all  淇锛?=鍏? home=浠呭洖妗岄潰鏀跺熬, all=鎵€鏈夋敹灏?(榛樿 0)
 *      fixdelay=400    寤惰繜姣 (榛樿 400)
 *
 * B) com.android.settings -- vivo 璐﹀彿椤靛祵鍏ヤ慨澶?(鍘嗗彶閬楃暀锛屼繚鐣?
 */
public class LauncherAnimProbe implements IXposedHookLoadPackage {

    private static final String TAG = "MultiFix";
    private static final String PKG_LAUNCHER = "com.bbk.launcher2";
    private static final String PKG_SETTINGS = "com.android.settings";
    /** SystemUI��WMShell�������������������������������������� */
    private static final String PKG_SYSTEMUI = "com.android.systemui";
    /**
     * vivo SPS/RMS (com.vivo.sps:rms) force-stops big apps every few minutes when memory
     * pressure is high, even when they are in the foreground (logs\94). spkill=1 guards it.
     */
    private static final String PKG_SPS = "com.vivo.sps";
    /**
     * Desktop "Scan" (com.vivo.vtouch). It registers a receiver with flags==0 from a thread pool,
     * which Android 14+ rejects with a SecurityException -> crash right after the user agreement
     * (logs\97). vtfix=1 pads those legacy registrations with RECEIVER_EXPORTED.
     */
    private static final String PKG_VTOUCH = "com.vivo.vtouch";
    /**
     * SafeCenter (com.vivo.safecenter). Its DomainHelper.init() registers a receiver with flags==0
     * on Android 14+ AMS (same pre-13 pattern as vtouch, see logs\98 / archive 2026-11-10) ->
     * SecurityException kills the ":ui" process. scfix=1 pads those registrations with
     * RECEIVER_EXPORTED; sclog=1 logs every patched registration.
     */
    private static final String PKG_SAFECENTER = "com.vivo.safecenter";
    /**
     * SmartKey (com.vivo.SmartKey) drives "screen off + long press volume-down".
     * On this ported ROM it delegates the flashlight to a vivo package that does not exist
     * (com.vivo.daemonService/.flashlight.VivoFlashlightService, see logs\101), so nothing
     * happens. sktorch=1 bridges that call to SystemUI, which may call setTorchMode().
     */
    private static final String PKG_SMARTKEY = "com.vivo.SmartKey";
    private static final String PKG_VIVO_DAEMON = "com.vivo.daemonService";
    /**
     * 通信共享 / 连接中心 (logs\108). ConnBase bundles its own vivo.util.VLog stub which
     * writes through android.util.Log with a "_V_" tag prefix, but logd rate-limits the
     * process (250 lines/s) and drops exactly the interesting lines. This branch tees
     * VLog to a file so the handshake can be observed.
     */
    private static final String PKG_CONNBASE = "com.vivo.connbase";
    private static final String PKG_CONNBASE_CC = "com.vivo.connbase.connectcenter";
    /**
     * vivo account / cloud. On this ported ROM com.vivo.ic.SystemUtils.getUfsid() finds neither
     * /sys/ufs/ufsid nor /sys/block/mmcblk0/device/cid (Lenovo kernel), so the account SDK puts a
     * shared dummy "0123456789..." in the "ec" request param -> the cloud cannot tell one such
     * device from another and never registers the tablet as a vivo device (logs\121).
     * ufsid=1 returns a stable synthetic 40-hex id instead.
     */
    private static final String PKG_ACCOUNT = "com.bbk.account";
    private static final String PKG_CLOUD = "com.bbk.cloud";
    /** Internal broadcast: SmartKey -> SystemUI "flip the torch". */
    private static final String ACTION_TORCH = "com.launcheranim.probe.action.TOGGLE_TORCH";
    /**
     * WMShell 鐨?VivoMultiTaskCoordinator 閲岋細
     *   IN_EM_FACTORY_MODE = "1".equals(SystemProperties.get("ro.factory.authorized","0"))
     * 涓?true 鏃?moveTasksToVivoMultiTask 鐩存帴 return false锛?in em factory mode"锛夛紝
     * ��������������������������������������������������������?
     * ���������������������?prop ������?1��logs\43 / logs\81������€����� SystemUI ��������������� 0�?
     * 鍏跺畠杩涚▼锛堝挨鍏?launcher 鐨?s4.a.k锛変粛鐪嬪埌 1銆?
     */
    private static final String FACTORY_PROP = "ro.factory.authorized";
    private static final String CFG = "/data/local/tmp/lafix.cfg";

    private static volatile File logFile;
    private static volatile String lastEndTarget = "";
    private static volatile Object lastConsumer;
    private static volatile Object lastTargetSet;
    /** 涓婁竴娆?onGestureEnded 鐨?uptimeMillis锛? 琛ㄧず杩樻病鏈夎繃锛?*/
    private static volatile long lastEndMs = -100000L;
    /** �€������?VivoSfAnimaHelper �������B ������������?hideFloatingIconView�?*/
    private static volatile Object lastSfHelper;
    private static volatile String lastPkg = "";

    /**
     * 涓荤嚎绋?Handler 蹇呴』鎯版€у垱寤恒€?
     * 鍧戯細鍐欐垚 static final new Handler(Looper.getMainLooper()) 鏃讹紝绫诲湪杩涚▼鏃╂湡琚姞杞斤紝
     * main looper 鍙兘杩樻槸 null锛岄潤鎬佸垵濮嬪寲鎶涘紓甯镐細璁╂暣涓ā鍧楅潤榛樺け鏁?
     * (launcher 涓?settings 鍚屾椂涓嶅姞杞斤紝涓旀棩蹇楅噷娌℃湁浠讳綍璁板綍)銆?
     */
    private static volatile Handler mainHandler;

    private static Handler main() {
        Handler h = mainHandler;
        if (h == null) {
            synchronized (LauncherAnimProbe.class) {
                h = mainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    mainHandler = h;
                }
            }
        }
        return h;
    }

    private static void log(String msg) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + msg;
        XposedBridge.log(TAG + ": " + line);
        try {
            android.util.Log.i(TAG, line);
        } catch (Throwable ignored) {
        }
        File f = logFile;
        if (f == null) {
            return;
        }
        FileWriter fw = null;
        try {
            fw = new FileWriter(f, true);
            fw.write(line + "\n");
        } catch (Throwable ignored) {
        } finally {
            if (fw != null) {
                try {
                    fw.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Diagnostics only: trace the recents plugin kill path
     * (KillAppManager -> c3.g (SPS speedup) / ActivityManagerWrapper (ATMS)).
     * The recents UI is the plugin apk /system/app/QuickstepPlugin, loaded by the launcher.
     */
    private void hookPluginProbe(ClassLoader cl) {
        java.lang.ClassLoader[] loaders = new java.lang.ClassLoader[]{
                cl, cl == null ? null : cl.getParent()
        };
        String[] names = {
                "com.vivo.recents.recents.utils.KillAppManager",
                "com.vivo.recents.recents.utils.BaseKillAppManager",
                "com.vivo.recents.system.ActivityManagerWrapper",
                "c3.g", "g3.b"
        };
        for (String cn : names) {
            Class<?> c = null;
            for (java.lang.ClassLoader l : loaders) {
                if (l == null) {
                    continue;
                }
                try {
                    c = Class.forName(cn, false, l);
                    break;
                } catch (Throwable ignored) {
                }
            }
            if (c == null) {
                log("probe: " + cn + " NOT FOUND");
                continue;
            }
            int n = 0;
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                String mn = m.getName();
                boolean want = mn.contains("removeTask") || mn.equals("killApp")
                        || cn.startsWith("c3.") || cn.startsWith("g3.");
                if (!want) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            log("probe: " + param.method.getDeclaringClass().getSimpleName()
                                    + "." + param.method.getName() + "(" + spsArgs(param.args) + ")");
                        }
                    });
                    n++;
                } catch (Throwable ignored) {
                }
            }
            log("probe: " + cn + " hooks=" + n);
        }
    }

    /**
     * Diagnostics only: who asks the system to remove a task when a recents card is swiped away.
     * Logs into launcheranim.log as "swipeprobe: ...".
     */
    private void hookSwipeRemoveProbe(ClassLoader cl) {
        try {
            Class<?> p = XposedHelpers.findClass("android.app.ActivityTaskManager$Stub$Proxy", cl);
            for (java.lang.reflect.Method m : p.getDeclaredMethods()) {
                if ("removeTask".equals(m.getName())) {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            log("swipeprobe: ATMS.removeTask(" + spsArgs(param.args) + ") thread="
                                    + Thread.currentThread().getName());
                        }
                    });
                }
            }
            log("swipeprobe: ATMS proxy hooked");
        } catch (Throwable t) {
            log("swipeprobe: ATMS proxy -> " + t);
        }
        try {
            Class<?> c = XposedHelpers.findClass(
                    "com.android.systemui.shared.system.ActivityManagerWrapper", cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!"removeTaskInner".equals(m.getName()) && !"removeTask".equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        log("swipeprobe: AMWrapper." + param.method.getName()
                                + "(" + spsArgs(param.args) + ")");
                    }
                });
            }
            log("swipeprobe: AMWrapper hooked");
        } catch (Throwable t) {
            log("swipeprobe: AMWrapper -> " + t);
        }
    }

    private static void glog(String msg) {
        if ("1".equals(cfg().get("gdiag"))) {
            log(msg);
        }
    }

    private static final Map<String, String> CFG_CACHE = new HashMap<>();
    private static volatile long cfgMtime = -1L;
    /** 当前读取的 cfg 路径（vtouch 进程读不到 /data/local/tmp，改读自己 data 目录里的副本）。 */
    private static volatile String cfgPath = CFG;
    private static volatile String cfgPathUsed = "";

    private static synchronized Map<String, String> cfg() {
        // system_app (com.vivo.vtouch, uid 1000) 读不到 /data/local/tmp/lafix.cfg（SELinux，
        // shell_data_file），所以 vtouch 分支会把 cfgPath 换成它自己 data 目录下的副本。
        String path = cfgPath;
        File f = new File(path);
        long m = f.exists() ? f.lastModified() : 0L;
        if (m == cfgMtime && path.equals(cfgPathUsed) && !CFG_CACHE.isEmpty()) {
            return CFG_CACHE;
        }
        CFG_CACHE.clear();
        cfgMtime = m;
        cfgPathUsed = path;
        if (f.exists()) {
            BufferedReader br = null;
            try {
                br = new BufferedReader(new FileReader(f));
                String s;
                while ((s = br.readLine()) != null) {
                    s = s.trim();
                    // 2026-11-24: 刷机种子 cfg 带 UTF-8 BOM 时首行键会变成 "\uFEFFiconsmart"，
                    // 导致第一行 key（终版包里正是 iconsmart=1）静默失效。这里统一剥掉 BOM。
                    while (!s.isEmpty()
                            && (s.charAt(0) == '\uFEFF' || s.charAt(0) == '\u200B')) {
                        s = s.substring(1).trim();
                    }
                    if (s.isEmpty() || s.startsWith("#")) {
                        continue;
                    }
                    int i = s.indexOf('=');
                    if (i > 0) {
                        CFG_CACHE.put(s.substring(0, i).trim(), s.substring(i + 1).trim());
                    }
                }
            } catch (Throwable ignored) {
                XposedBridge.log("MultiFix: CFG? read failed path=" + path + " err=" + ignored);
            } finally {
                if (br != null) {
                    try {
                        br.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (!CFG_CACHE.containsKey("diag")) {
            CFG_CACHE.put("diag", "1");
        }
        if (!CFG_CACHE.containsKey("fix")) {
            CFG_CACHE.put("fix", "0");
        }
        if (!CFG_CACHE.containsKey("fixdelay")) {
            CFG_CACHE.put("fixdelay", "400");
        }
        if (!CFG_CACHE.containsKey("wbfit")) {
            CFG_CACHE.put("wbfit", "1");
        }
        if (!CFG_CACHE.containsKey("spkill")) {
            CFG_CACHE.put("spkill", "1");
        }
        if (!CFG_CACHE.containsKey("spkillblock")) {
            CFG_CACHE.put("spkillblock", "com.vivo.pem");
        }
        if (!CFG_CACHE.containsKey("spkillquick")) {
            // 2026-11-22: RMS 自动快清（线程名 nrms-am-quick）会周期性杀前台大应用（原神实测每 ~5 分钟），
            // 用户上滑结束应用走的是 single-cleaner，不受影响 ⇒ 默认只拦「quick」这条线。
            CFG_CACHE.put("spkillquick", "1");
        }
        if (!CFG_CACHE.containsKey("spkillreason")) {
            // 2026-11-22: sps 进程是 system_app(uid 1000)，读不到 /data/local/tmp/lafix.cfg（shell_data_file），
            // 只能吃默认值 ⇒ 把「RMS 低内存强杀」默认就拦下（实测原神每 ~5 分钟被它杀一次）。
            CFG_CACHE.put("spkillreason", "low memory");
        }
        if (!CFG_CACHE.containsKey("spkilllog")) {
            CFG_CACHE.put("spkilllog", "1");
        }
        if (!CFG_CACHE.containsKey("ufsid")) {
            CFG_CACHE.put("ufsid", "1");
        }
        if (!CFG_CACHE.containsKey("cbinit")) {
            CFG_CACHE.put("cbinit", "1");
        }
        if (!CFG_CACHE.containsKey("recentsfix")) {
            CFG_CACHE.put("recentsfix", "0");
        }
        if (!CFG_CACHE.containsKey("wbcard")) {
            CFG_CACHE.put("wbcard", "1");
        }
        if (!CFG_CACHE.containsKey("gdiag")) {
            CFG_CACHE.put("gdiag", "0");
        }
        // 2026-11-23: �����������������������gridforce=6x6 (��x�?��griddiag=1 ����������������?
        if (!CFG_CACHE.containsKey("griddiag")) {
            CFG_CACHE.put("griddiag", "0");
        }
        if (!CFG_CACHE.containsKey("gridforce")) {
            CFG_CACHE.put("gridforce", "");
        }
        if (!CFG_CACHE.containsKey("vtfix")) {
            CFG_CACHE.put("vtfix", "1");
        }
        if (!CFG_CACHE.containsKey("vtlog")) {
            CFG_CACHE.put("vtlog", "1");
        }
        if (!CFG_CACHE.containsKey("vtdiag")) {
            CFG_CACHE.put("vtdiag", "0");
        }
        if (!CFG_CACHE.containsKey("vtcam")) {
            CFG_CACHE.put("vtcam", "1");
        }
        if (!CFG_CACHE.containsKey("scfix")) {
            CFG_CACHE.put("scfix", "1");
        }
        if (!CFG_CACHE.containsKey("sclog")) {
            CFG_CACHE.put("sclog", "0");
        }
        if (!CFG_CACHE.containsKey("sktorch")) {
            CFG_CACHE.put("sktorch", "1");
        }
        if (!CFG_CACHE.containsKey("sktorchlog")) {
            CFG_CACHE.put("sktorchlog", "1");
        }
        // 2026-11-23: ����€���������������?���€?0=����������(�����) 1=������?���) 2=�����������?����?
        if (!CFG_CACHE.containsKey("seticonmode")) {
            CFG_CACHE.put("seticonmode", "1");
        }
        if (!CFG_CACHE.containsKey("seticonlog")) {
            CFG_CACHE.put("seticonlog", "0");
        }
        if (!CFG_CACHE.containsKey("seticonfixed")) {
            CFG_CACHE.put("seticonfixed", "");
        }
        // ���������������������€���� theme_id �������������������������17107751 = vivo ����?        // 1141 = ������������������/data/bbkcore/theme ���€���� description.xml��isThirdThemeIcon=0���€?
        if (!CFG_CACHE.containsKey("seticondefid")) {
            CFG_CACHE.put("seticondefid", "17107751,1141");
        }
        return CFG_CACHE;
    }

    private static boolean diag() {
        return "1".equals(cfg().get("diag"));
    }

    private static int fixDelay() {
        try {
            return Integer.parseInt(cfg().get("fixdelay"));
        } catch (Throwable t) {
            return 400;
        }
    }

    // ===================== desktop grid (columns x rows) =====================
    // vivo BBK launcher never stores the grid in launcher3's device_profiles.xml (that file
    // only has 3x3/4x4/5x5 and is unused); the real grid lives in
    //   (a) com.bbk.launcher2.environment.LauncherEnvironmentManagerMain.e/z1() -> fields t/u
    //       (exposed as IEnvironmentMain.L8()/S7()), and
    //   (b) prefs "com.bbk.launcher2.layout" {newCountX,newCountY,launcher_newCountX_2,...}
    //   (c) Settings.Global/System "current_desktop_layout" == k3.c.e(cols,rows) code
    //       (only 9 hard-coded pairs: 4x5,4x6,5x6,5x7,5x9,4x7,3x4,6x4,6x5).
    private static volatile int[] gForcePair = null;
    private static volatile int gLastCols = -1;
    private static volatile int gLastRows = -1;
    private static volatile int gLastCode = -1;
    private static volatile int gLogBudget = 40;
    private static volatile ClassLoader gCl = null;

    private static int[] gridForce() {
        int[] cached = gForcePair;
        if (cached != null) {
            return cached.length == 0 ? null : cached;
        }
        String s = cfg().get("gridforce");
        int[] out = new int[0];
        try {
            if (s != null && s.indexOf('x') > 0) {
                String[] p = s.trim().split("[xX,\\s]+");
                int x = Integer.parseInt(p[0].trim());
                int y = Integer.parseInt(p[1].trim());
                if (x >= 3 && x <= 12 && y >= 3 && y <= 12) {
                    out = new int[]{x, y};
                }
            }
        } catch (Throwable ignored) {
        }
        gForcePair = out;
        return out.length == 0 ? null : out;
    }

    private static int getIntField(Object o, String name) {
        try {
            java.lang.reflect.Field f = o.getClass().getField(name);
            f.setAccessible(true);
            return f.getInt(o);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void setIntField(Object o, String name, int v) {
        try {
            java.lang.reflect.Field f = o.getClass().getField(name);
            f.setAccessible(true);
            f.setInt(o, v);
        } catch (Throwable ignored) {
        }
    }

    private static void setStaticInt(String cls, String name, int v) {
        try {
            Class<?> c = Class.forName(cls, false, gCl);
            java.lang.reflect.Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            try {
                f.setInt(null, v);
            } catch (Throwable ignored) {
                java.lang.reflect.Field m = java.lang.reflect.Field.class.getDeclaredField("accessFlags");
                m.setAccessible(true);
                m.setInt(f, f.getModifiers() & ~java.lang.reflect.Modifier.FINAL);
                f.setInt(null, v);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String launcherLayoutPrefs() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app == null) {
                return "app=null";
            }
            android.content.SharedPreferences sp = ((android.content.Context) app)
                    .getSharedPreferences("com.bbk.launcher2.layout", 0);
            return sp.getAll().toString();
        } catch (Throwable t) {
            return "ERR " + t;
        }
    }

    private static void gridLog(String m) {
        if (gLogBudget > 0) {
            gLogBudget--;
            log("[grid] " + m);
        }
    }

    /** Push the forced pair into the environment instance + the cached statics. */
    private static void applyGridForce(Object env) {
        int[] f = gridForce();
        if (f == null) {
            return;
        }
        if (env != null) {
            setIntField(env, "t", f[0]);
            setIntField(env, "u", f[1]);
        }
        setStaticInt("com.bbk.launcher2.launcherCommon.BaseApplication", "e", f[0]);
        setStaticInt("com.bbk.launcher2.launcherCommon.BaseApplication", "f", f[1]);
        setStaticInt("k3.b", "j", f[0]);
        setStaticInt("k3.b", "k", f[1]);
    }

    private void hookGridDiag(final ClassLoader cl) {
        gCl = cl;
        final int[] f0 = gridForce();
        log("[grid] install force=" + (f0 == null ? "none" : f0[0] + "x" + f0[1])
                + " prefs=" + launcherLayoutPrefs());
        Class<?> env = XposedHelpers.findClassIfExists(
                "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain", cl);
        if (env == null) {
            log("[grid] env class NOT FOUND");
        } else {
            try {
                XposedBridge.hookMethod(env.getDeclaredMethod("z1"), new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        gridLog("z1() ENTER prefs=" + launcherLayoutPrefs());
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        gridLog("z1() EXIT t=" + getIntField(p.thisObject, "t")
                                + " u=" + getIntField(p.thisObject, "u"));
                        applyGridForce(p.thisObject);
                        gridLog("z1() forced t=" + getIntField(p.thisObject, "t")
                                + " u=" + getIntField(p.thisObject, "u"));
                    }
                });
            } catch (Throwable t) {
                log("[grid] z1 hook fail " + t);
            }
            try {
                XposedBridge.hookMethod(env.getDeclaredMethod("Ga", int.class, int.class),
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam p) {
                                gridLog("Ga(" + p.args[0] + "," + p.args[1] + ")");
                            }

                            @Override
                            protected void afterHookedMethod(MethodHookParam p) {
                                applyGridForce(p.thisObject);
                            }
                        });
            } catch (Throwable t) {
                log("[grid] Ga hook fail " + t);
            }
            try {
                XposedBridge.hookMethod(env.getDeclaredMethod("L8"), new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        int[] f = gridForce();
                        if (f != null) {
                            p.setResult(Integer.valueOf(f[0]));
                        }
                        int v = ((Integer) p.getResult()).intValue();
                        if (v != gLastCols) {
                            gLastCols = v;
                            gridLog("L8() cols -> " + v);
                        }
                    }
                });
            } catch (Throwable t) {
                log("[grid] L8 hook fail " + t);
            }
            try {
                XposedBridge.hookMethod(env.getDeclaredMethod("S7"), new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        int[] f = gridForce();
                        if (f != null) {
                            p.setResult(Integer.valueOf(f[1]));
                        }
                        int v = ((Integer) p.getResult()).intValue();
                        if (v != gLastRows) {
                            gLastRows = v;
                            gridLog("S7() rows -> " + v);
                        }
                    }
                });
            } catch (Throwable t) {
                log("[grid] S7 hook fail " + t);
            }
        }
        // layout code table: k3.c.T() = e(L8(), S7()); e(cols,rows) -> current_desktop_layout
        Class<?> mc = XposedHelpers.findClassIfExists("k3.c", cl);
        if (mc == null) {
            log("[grid] k3.c NOT FOUND");
            return;
        }
        try {
            XposedBridge.hookMethod(mc.getDeclaredMethod("T"), new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    int v = ((Integer) p.getResult()).intValue();
                    if (v != gLastCode) {
                        gLastCode = v;
                        gridLog("k3.c.T() layout code -> " + v);
                    }
                }
            });
        } catch (Throwable t) {
            log("[grid] k3.c.T hook fail " + t);
        }
        try {
            XposedBridge.hookMethod(mc.getDeclaredMethod("e", int.class, int.class),
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            int[] f = gridForce();
                            if (f != null
                                    && ((Integer) p.args[0]).intValue() == f[0]
                                    && ((Integer) p.args[1]).intValue() == f[1]) {
                                // 8 == the "6 columns" family code (6x5); keeps icon-size tables sane
                                p.setResult(Integer.valueOf(8));
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            gridLog("k3.c.e(" + p.args[0] + "," + p.args[1] + ") -> " + p.getResult());
                        }
                    });
        } catch (Throwable t) {
            log("[grid] k3.c.e hook fail " + t);
        }
        try {
            XposedBridge.hookMethod(mc.getDeclaredMethod("a", int.class), new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    gridLog("k3.c.a(" + p.args[0] + ") iconScale -> " + p.getResult());
                }
            });
        } catch (Throwable t) {
            log("[grid] k3.c.a hook fail " + t);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        // 2026-11-14 (logs\151 §8): global ro.product.manufacturer is LENOVO (so Lenovo's
        // camera / Morpho portrait-tracking does not hit its broken vivo branch), but vivo's
        // account SDK only accepts vivo/bbk/jovi. Fake it back per process.
        // NOTE: the account entry lives in the Settings process, so Settings must be here.
        switch (lp.packageName) {
            case "com.bbk.account":
            case "com.bbk.cloud":
            case "com.bbk.appstore":
            case "com.android.settings":
            case "com.vivo.settings":
                try {
                    hookFakeVivoMaker(lp.classLoader);
                } catch (Throwable t) {
                    log("hookFakeVivoMaker fatal(" + lp.packageName + "): " + t);
                }
                break;
            default:
                break;
        }

        // system_app（settings / systemui，uid 1000）读不到 /data/local/tmp/lafix.cfg
        // （SELinux: shell_data_file）⇒ 若自己 data 目录下有副本就改读副本，
        // 否则 iconneed/iconforce2 这类"逐进程开关"在这些进程里只能吃默认值（=0，永不生效）。
        useOwnCfgIfAny(lp.appInfo);

        if (cfgInt("iconforce", 0) == 1
                && ("com.android.systemui".equals(lp.packageName)
                || "com.android.settings".equals(lp.packageName)
                || "com.vivo.settings".equals(lp.packageName)
                || "com.android.launcher".equals(lp.packageName))) {
            // 共享图标出口：这些进程自己也会调 framework 的 IconRedrawManger.createIconBitmap
            try {
                logFile = new File(lp.appInfo.dataDir, "files/launcheranim.log");
            } catch (Throwable t) {
                logFile = null;
            }
            try {
                hookIconForce(lp.classLoader);
            } catch (Throwable t) {
                log("hookIconForce fatal(" + lp.packageName + "): " + t);
            }
        }

        // 泛化修法 iconforce2：com.vivo.content.IconRedrawManger.createIconBitmap 是
        // launcher / 最近任务 / 设置 / 各宿主共用的 framework 图标出口，逐进程都装一份，
        // ������ȫ����������������ֻ��"ԭ������=������ �� ������������"����
        if (cfgInt("iconforce2", 0) == 1) {
            if (LOG_PKGS_F2.contains(lp.packageName)) {
                try {
                    logFile = new File(lp.appInfo.dataDir, "files/launcheranim.log");
                } catch (Throwable t) {
                    logFile = null;
                }
            }
            try {
                hookIconForce2(lp.classLoader);
            } catch (Throwable t) {
                log("hookIconForce2 fatal(" + lp.packageName + "): " + t);
            }
        }

        // 修法 iconneed（默认 0）：把 framework 的"主题是否供图"判定对齐到 launcher 内置 aar
        // （com.example.iconredrawmanager.IconRedrawManager.isThemePackageIconRedraw）：
        // 只有主题目录里真的有 icons/<pkg>.png 才允许"跳过重绘"；否则改成 false，让 framework
        // 自己走 redrawIcon()（原生 mask + 留白 + 圆角），不叠加任何自研缩放/圆角。
        // 与 iconforce2 一样逐进程装（launcher / 设置 / SystemUI 最近任务共用同一个出口）。
        if (cfgInt("iconneed", 0) == 1) {
            if (LOG_PKGS_F2.contains(lp.packageName)) {
                try {
                    logFile = new File(lp.appInfo.dataDir, "files/launcheranim.log");
                } catch (Throwable t) {
                    logFile = null;
                }
            }
            try {
                hookIconNeed(lp.classLoader);
            } catch (Throwable t) {
                log("hookIconNeed fatal(" + lp.packageName + "): " + t);
            }
            if (cfgInt("iconneedview", 0) == 1) {
                try {
                    hookIconViewDbg(lp.classLoader);
                } catch (Throwable t) {
                    log("hookIconViewDbg fatal(" + lp.packageName + "): " + t);
                }
            }
        }

        // Floating-layer (long-press / drag) icon: the preview bitmap is produced by
        // com.bbk.launcher2.ui.dragndrop.h.a/b/e -- a DIFFERENT path from the on-screen icon,
        // and it CROPS the artwork: dump drag_*.png shows plate 145 with art/plate 0.92 while the
        // icon drawable itself (dragdr_*.png == smart_out_*.png) is plate 140 with art/plate 0.74,
        // i.e. the overlay draws the art ~1.28x and clips the outer ring away ("满版/被裁切").
        // cfg dragicon (default 0 = OFF, see WARNING) / dragiconlog=1 dumps the produced bitmap.
        // WARNING 2026-11-24: dragicon=1 + dragiconmode=1 (the old default, which clears the bitmap
        // and calls v.draw()) turns the floating icon BLANK on this build -- the icon view paints
        // through a RenderNode, a software Canvas captures nothing (screenshot 61_drag_fixed.png:
        // the slot is empty and no floating tile appears). So the default is off and the default
        // mode is now 2 (draw the icon DRAWABLE, which is a software BitmapDrawable). Still needs
        // one real drag to confirm before it is switched on for the owner.
        if (PKG_LAUNCHER.equals(lp.packageName)
                && (cfgInt("dragicon", 0) == 1 || cfgInt("dragiconlog", 0) == 1)) {
            try {
                hookDragIcon(lp.classLoader);
            } catch (Throwable t) {
                log("hookDragIcon fatal(" + lp.packageName + "): " + t);
            }
        }

        // Recents (最近任务) card header icon: the vivo QuickstepPlugin runs inside the launcher
        // and is handed the RAW 240x240 task icon (margins (0,0,0,0)), so it renders "满版" while
        // the desktop tile is the same art at iconsmartsize 0.707. cfg recicon default 1 = on.
        if (PKG_LAUNCHER.equals(lp.packageName)
                && (cfgInt("recicon", 1) == 1 || cfgInt("reciconlog", 0) == 1)) {
            try {
                hookRecentsIcon(lp.classLoader);
            } catch (Throwable t) {
                log("hookRecentsIcon fatal(" + lp.packageName + "): " + t);
            }
        }

        if (PKG_LAUNCHER.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/launcheranim.log");
            } catch (Throwable t) {
                logFile = null;
            }
            log("=== launcher: probe va4 loaded");
            log("cfg: diag=" + cfg().get("diag") + " fix=" + cfg().get("fix")
                    + " fixdelay=" + fixDelay() + " nosf=" + cfg().get("nosf"));
            try {
                hookGestures(lp.classLoader);
            } catch (Throwable t) {
                log("hookGestures fatal: " + t);
            }
            try {
                hookClickGuard(lp.classLoader);
            } catch (Throwable t) {
                log("hookClickGuard fatal: " + t);
            }
            try {
                hookIconDebug(lp.classLoader);
            } catch (Throwable t) {
                log("hookIconDebug fatal: " + t);
            }
            if (cfgInt("iconforce", 0) == 1) {
                try {
                    hookIconForce(lp.classLoader);
                } catch (Throwable t) {
                    log("hookIconForce fatal: " + t);
                }
            }
            if (cfgInt("iconwhy", 0) == 1) {
                try {
                    hookIconWhy(lp.classLoader);
                } catch (Throwable t) {
                    log("hookIconWhy fatal: " + t);
                }
            }
            if (cfgInt("icontrace", 0) == 1) {
                try {
                    hookIconTrace(lp.classLoader);
                } catch (Throwable t) {
                    log("hookIconTrace fatal: " + t);
                }
            }
            try {
                hookDeviceType(lp.classLoader);
            } catch (Throwable t) {
                log("hookDeviceType fatal: " + t);
            }
            try {
                if (cfgInt("griddiag", 0) == 1 || gridForce() != null) {
                    hookGridDiag(lp.classLoader);
                }
            } catch (Throwable t) {
                log("hookGridDiag fatal: " + t);
            }
            try {
                hookSwipeRemoveProbe(lp.classLoader);
            } catch (Throwable t) {
                log("hookSwipeRemoveProbe fatal: " + t);
            }
            try {
                hookPluginProbe(lp.classLoader);
            } catch (Throwable t) {
                log("hookPluginProbe fatal: " + t);
            }
            try {
                if (cfgInt("aareye", 0) == 1) {
                    hookAarEye(lp.classLoader);
                } else if (cfgInt("aareye", 0) >= 2) {
                    hookAarEye(lp.classLoader);
                    hookAarChain(lp.classLoader);
                }
            } catch (Throwable t) {
                log("hookAarEye fatal: " + t);
            }
            // nosf=1锛氬彧闈?hookGestures 閲岀殑 isSfSwitchOpen / isCanStartSFAnima 杩斿洖 false銆?
            // ������������� s4.a �����������������launcher ������������������������?f30149e������?k�����
            // 璁鹃敊瀛楁锛堜緥濡?k=ro.factory.authorized锛変細鎶婂洖妗岄潰鏀跺熬涓€璧锋悶鍧忥紝瀵艰嚧鐐瑰浘鏍囨棤鏁堛€?
            return;
        }

        if (PKG_VTOUCH.equals(lp.packageName)) {
            // system_app 读不到 /data/local/tmp/lafix.cfg（SELinux: shell_data_file），
            // 用本应用 data 目录里的副本；没有就退回默认值（vtfix 默认 1，修复仍然生效）。
            try {
                String own = "/data/user_de/0/" + PKG_VTOUCH + "/files/lafix.cfg";
                if (new File(own).exists()) {
                    cfgPath = own;
                }
            } catch (Throwable ignored) {
            }
            try {
                logFile = new File("/data/user_de/0/" + PKG_VTOUCH + "/files/vtouchfix.log");
            } catch (Throwable t) {
                logFile = null;
            }
            String vproc = "?";
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                vproc = String.valueOf(at.getMethod("currentProcessName").invoke(null));
            } catch (Throwable ignored) {
            }
            log("=== vtouch: receiver flag + camera tag fix loaded, process=" + vproc
                    + " pid=" + android.os.Process.myPid() + " build=98/99");
            try {
                hookReceiverFlags(lp.classLoader);
            } catch (Throwable t) {
                log("hookReceiverFlags fatal: " + t);
            }
            try {
                hookCameraVendorTags(lp.classLoader);
            } catch (Throwable t) {
                log("hookCameraVendorTags fatal: " + t);
            }
            try {
                if ("1".equals(cfg().get("vtdiag"))) {
                    vtDiagFile = new File("/data/user_de/0/com.vivo.vtouch/files/vtdiag.log");
                    vtd("=== camera diag start, process=" + vproc);
                    hookCameraDiag(lp.classLoader);
                }
            } catch (Throwable t) {
                log("hookCameraDiag fatal: " + t);
            }
            return;
        }

        if (PKG_SAFECENTER.equals(lp.packageName)) {
            // system_app（uid 1000）同样读不到 /data/local/tmp/lafix.cfg（SELinux shell_data_file），
            // 用自己 data 目录里的副本；没有就走默认值（scfix 默认 1，修复照常生效）。
            try {
                String own = "/data/user_de/0/" + PKG_SAFECENTER + "/files/lafix.cfg";
                if (new File(own).exists()) {
                    cfgPath = own;
                }
            } catch (Throwable ignored) {
            }
            try {
                logFile = new File("/data/user_de/0/" + PKG_SAFECENTER + "/files/safecenterfix.log");
            } catch (Throwable t) {
                logFile = null;
            }
            String sproc = "?";
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                sproc = String.valueOf(at.getMethod("currentProcessName").invoke(null));
            } catch (Throwable ignored) {
            }
            log("=== safecenter: receiver flag fix loaded, process=" + sproc
                    + " pid=" + android.os.Process.myPid() + " scfix=" + cfg().get("scfix"));
            try {
                hookReceiverFlagsFor(lp.classLoader, "safecenter", "scfix", "sclog");
            } catch (Throwable t) {
                log("hookReceiverFlagsFor(safecenter) fatal: " + t);
            }
            return;
        }

        if (PKG_SMARTKEY.equals(lp.packageName)) {
            // ordinary app uid, but SELinux may still block /data/local/tmp -> prefer own copy
            try {
                String own = "/data/user_de/0/" + PKG_SMARTKEY + "/files/lafix.cfg";
                if (new File(own).exists()) {
                    cfgPath = own;
                }
            } catch (Throwable ignored) {
            }
            try {
                logFile = new File(lp.appInfo.dataDir, "files/smartkeyfix.log");
            } catch (Throwable t) {
                logFile = null;
            }
            log("=== smartkey: torch bridge loaded, pid=" + android.os.Process.myPid()
                    + " sktorch=" + cfg().get("sktorch"));
            try {
                hookSmartKeyTorch(lp.classLoader);
            } catch (Throwable t) {
                log("hookSmartKeyTorch fatal: " + t);
            }
            return;
        }

        if (PKG_SETTINGS.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/multifix.log");
            } catch (Throwable t) {
                logFile = null;
            }
            log("=== settings: account fix loaded");
            hookAccountFix(lp.classLoader);
            try {
                hookPwdTile(lp.classLoader);
            } catch (Throwable t) {
                log("hookPwdTile fatal: " + t);
            }
            try {
                hookLockPwdEntry(lp.classLoader);
            } catch (Throwable t) {
                log("hookLockPwdEntry fatal: " + t);
            }
            try {
                hookTileDiag(lp.classLoader);
            } catch (Throwable t) {
                log("hookTileDiag fatal: " + t);
            }
            try {
                hookTileTitle(lp.classLoader);
            } catch (Throwable t) {
                log("hookTileTitle fatal: " + t);
            }
        }

        if (PKG_SYSTEMUI.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/multifix_sysui.log");
            } catch (Throwable t) {
                logFile = null;
            }
            log("=== systemui: probe loaded");
            hookWorkbenchGate(lp.classLoader);
            hookWorkbenchCardFit(lp.classLoader);
            hookGestureProbe(lp.classLoader);
            hookWorkbenchScale(lp.classLoader);
            hookLowBatteryCountdown(lp.classLoader);
            try {
                hookTorchBridge(lp.classLoader);
            } catch (Throwable t) {
                log("hookTorchBridge fatal: " + t);
            }
            try {
                hookPopMenuMaterial(lp.classLoader);
            } catch (Throwable t) {
                log("hookPopMenuMaterial fatal: " + t);
            }
            try {
                hookShadeBlurSwitch(lp.classLoader);
            } catch (Throwable t) {
                log("hookShadeBlurSwitch fatal: " + t);
            }
        }

        if (PKG_SPS.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/spkill.log");
            } catch (Throwable t) {
                logFile = null;
            }
            String proc = "?";
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                proc = String.valueOf(at.getMethod("currentProcessName").invoke(null));
            } catch (Throwable ignored) {
            }
            log("=== sps: rms kill guard loaded, process=" + proc + " pid=" + android.os.Process.myPid());
            try {
                hookSpsKill(lp.classLoader);
            } catch (Throwable t) {
                log("hookSpsKill fatal: " + t);
            }
            return;
        }

        if (PKG_ACCOUNT.equals(lp.packageName) || PKG_CLOUD.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/ufsid.log");
            } catch (Throwable t) {
                logFile = null;
            }
            String aproc = "?";
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                aproc = String.valueOf(at.getMethod("currentProcessName").invoke(null));
            } catch (Throwable ignored) {
            }
            log("=== account/cloud: identity probe loaded, process=" + aproc
                    + " pid=" + android.os.Process.myPid());
            try {
                hookFakeVivoMaker(lp.classLoader);
            } catch (Throwable t) {
                log("hookFakeVivoMaker fatal: " + t);
            }
            try {
                if (!"0".equals(cfg().get("ufsid"))) {
                    hookUfsid(lp.classLoader);
                }
            } catch (Throwable t) {
                log("hookUfsid fatal: " + t);
            }
            return;
        }

        if (PKG_CONNBASE.equals(lp.packageName) || PKG_CONNBASE_CC.equals(lp.packageName)) {
            try {
                logFile = new File(lp.appInfo.dataDir, "files/connbase_probe.log");
            } catch (Throwable t) {
                logFile = null;
            }
            String cproc = "?";
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                cproc = String.valueOf(at.getMethod("currentProcessName").invoke(null));
            } catch (Throwable ignored) {
            }
            log("=== connbase: probe loaded, process=" + cproc
                    + " pid=" + android.os.Process.myPid());
            try {
                if (!"0".equals(cfg().get("cbinit"))) {
                    forceInitHandoffClasses(lp.classLoader);
                }
            } catch (Throwable t) {
                log("forceInitHandoffClasses fatal: " + t);
            }
            try {
                hookConnBaseLog(lp.classLoader, lp.appInfo.dataDir);
            } catch (Throwable t) {
                log("hookConnBaseLog fatal: " + t);
            }
            return;
        }
    }

    /**
     * Force-init the connbase classes whose static initialiser needs a Looper, from the main
     * thread, before any worker thread touches them. com.vivo.handoff.core.c5.j does
     *   static final Handler f = new b(Looper.myLooper());
     * and the first caller on this ROM is a ScheduledThreadPool worker
     * (c5.c.j0 <- DeviceSwitch) -> NPE -> ExceptionInInitializerError, and every later access
     * throws NoClassDefFoundError, which silently kills the whole cowork notification channel
     * (onDeviceStateChanged / onDeviceSwitchChange ...) for the rest of the process lifetime.
     */
    private void forceInitHandoffClasses(ClassLoader cl) {
        String[] names = {
                "com.vivo.handoff.core.c5.j"
        };
        for (String n : names) {
            try {
                Class.forName(n, true, cl);
                log("cbinit: " + n + " initialized ok (thread=" + Thread.currentThread().getName() + ")");
            } catch (Throwable t) {
                log("cbinit: " + n + " FAILED " + t);
            }
        }
    }

    /** Stable synthetic UFS id, 40 uppercase hex chars, one per device. */
    private static volatile String fakeUfsid;

    private static String ufsidValue() {
        String v = fakeUfsid;
        if (v != null) {
            return v;
        }
        StringBuilder sb = new StringBuilder();
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(("vivo-ufsid|" + android.os.Build.SERIAL + "|"
                    + android.os.Build.MODEL + "|" + android.os.Build.FINGERPRINT)
                    .getBytes("UTF-8"));
            for (byte b : d) {
                sb.append(String.format("%02X", b));
            }
        } catch (Throwable t) {
            sb.setLength(0);
            sb.append("0123456789ABCDEF0123456789ABCDEF01234567");
        }
        fakeUfsid = sb.toString();
        return fakeUfsid;
    }

    /**
     * 2026-11-14 (logs\151): fake manufacturer back to vivo inside vivo's own processes.
     *
     * Background: global ro.product.manufacturer was switched to LENOVO because Lenovo's
     * camera "Portrait tracking" (Morpho libmorpho_auto_framing.so) selects a code branch by
     * manufacturer and the vivo branch executes garbage (SIGILL). But the vivo account SDK
     * (AccountUtils.isVivoPhone) only accepts vivo/bbk/jovi, so global LENOVO breaks login.
     *
     * => keep the device-wide value LENOVO (native-safe) and fake vivo only here
     *    (scope: com.bbk.account / com.bbk.cloud).
     * cfg: fakemaker=1 on (default), 0 off.
     */
    private void hookFakeVivoMaker(ClassLoader cl) {
        if ("0".equals(cfg().get("fakemaker"))) {
            log("fakemaker=0, skip");
            return;
        }
        final String FAKE = "vivo";

        // 1) Build.MANUFACTURER (static field initialised at runtime, so reflection can set it)
        try {
            java.lang.reflect.Field f = android.os.Build.class.getDeclaredField("MANUFACTURER");
            f.setAccessible(true);
            Object old = f.get(null);
            f.set(null, FAKE);
            log("fakemaker: Build.MANUFACTURER " + old + " -> " + android.os.Build.MANUFACTURER);
        } catch (Throwable t) {
            log("fakemaker: set Build.MANUFACTURER failed: " + t);
        }

        // 2) direct property reads
        try {
            XposedHelpers.findAndHookMethod("android.os.SystemProperties", cl, "get",
                    String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if ("ro.product.manufacturer".equals(p.args[0])) {
                                p.setResult(FAKE);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod("android.os.SystemProperties", cl, "get",
                    String.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if ("ro.product.manufacturer".equals(p.args[0])) {
                                p.setResult(FAKE);
                            }
                        }
                    });
            log("fakemaker: SystemProperties.get hooked");
        } catch (Throwable t) {
            log("fakemaker: hook SystemProperties failed: " + t);
        }

        // 3) belt and braces: the SDK helper itself
        try {
            XposedHelpers.findAndHookMethod(
                    "com.bbk.account.base.utils.AccountUtils", cl, "isVivoPhone",
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam p) {
                            return Boolean.TRUE;
                        }
                    });
            log("fakemaker: AccountUtils.isVivoPhone -> true");
        } catch (Throwable t) {
            log("fakemaker: hook AccountUtils failed (class may differ): " + t);
        }
    }

    private void hookUfsid(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("com.vivo.ic.SystemUtils", cl);
        if (c == null) {
            log("ufsid: com.vivo.ic.SystemUtils not found in this process");
            return;
        }
        int n = 0;
        String[] names = {"getUfsid", "getUfsId", "getEmmcId"};
        for (final String name : names) {
            try {
                java.lang.reflect.Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        String v = ufsidValue();
                        log("ufsid: " + name + "() -> " + v);
                        return v;
                    }
                });
                n++;
            } catch (Throwable ignored) {
            }
        }
        log("ufsid: hooked " + n + " method(s) on " + c.getName() + ", value=" + ufsidValue());
    }

    /**
     * Tee com.vivo.connbase's VLog (bundled stub -> android.util.Log with "_V_" prefix)
     * into files/connbase_probe.log. Also force EasyLog to VERBOSE and log the platform
     * cipher (vivo TEE) support decision, which is the suspected blocker (logs\108).
     */
    private static final java.util.concurrent.LinkedBlockingQueue<String> CB_Q =
            new java.util.concurrent.LinkedBlockingQueue<String>(50000);
    private static volatile boolean cbWriterStarted = false;

    private static void cbStartWriter(final File f) {
        if (cbWriterStarted) {
            return;
        }
        cbWriterStarted = true;
        try {
            if (f.length() > 4L * 1024 * 1024) {
                File old = new File(f.getAbsolutePath() + ".1");
                if (old.exists()) {
                    old.delete();
                }
                f.renameTo(old);
            }
        } catch (Throwable ignored) {
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                FileWriter fw = null;
                while (true) {
                    try {
                        if (fw == null) {
                            fw = new FileWriter(f, true);
                        }
                        String line = CB_Q.take();
                        fw.write(line);
                        fw.write("\n");
                        for (int i = 0; i < 200; i++) {
                            String more = CB_Q.poll();
                            if (more == null) {
                                break;
                            }
                            fw.write(more);
                            fw.write("\n");
                        }
                        fw.flush();
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable th) {
                        try {
                            if (fw != null) {
                                fw.close();
                            }
                        } catch (Throwable ignored) {
                        }
                        fw = null;
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException ie2) {
                            return;
                        }
                    }
                }
            }
        }, "connbase-probe-writer");
        t.setDaemon(true);
        t.start();
    }

    private static void cbLog(String tag, String msg, Throwable th) {
        try {
            String ts = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
            String line = ts + " [" + tag + "] " + msg;
            if (th != null) {
                String st = android.util.Log.getStackTraceString(th);
                if (st != null && st.length() > 600) {
                    st = st.substring(0, 600);
                }
                line = line + " || " + st;
            }
            if (line.length() > 2000) {
                line = line.substring(0, 2000) + "...";
            }
            if (!CB_Q.offer(line)) {
                CB_Q.poll();
                CB_Q.offer(line);
            }
        } catch (Throwable ignored) {
        }
    }

    private void hookConnBaseLog(ClassLoader cl, String dataDir) {
        // Opt-in: logging everything ConnBase emits is heavy, so only attach when the
        // marker file exists (create it, then restart com.vivo.connbase -- no reboot).
        File on = new File(dataDir, "files/cb_probe_on");
        if (!on.exists()) {
            log("connbase: probe disabled (no cb_probe_on)");
            return;
        }
        File f = new File(dataDir, "files/connbase_probe.log");
        cbStartWriter(f);
        cbLog("probe", "attached in pid=" + android.os.Process.myPid(), null);

        // 1) EasyLog level -> VERBOSE (App.onCreate picks 4 unless vivo.connbase.debug.ctrl=1)
        try {
            final Class<?> easy = Class.forName("com.vivo.easy.logger.EasyLog", false, cl);
            XposedBridge.hookAllMethods(easy, "setLevel", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length == 1) {
                        p.args[0] = Integer.valueOf(0);
                    }
                }
            });
            try {
                java.lang.reflect.Field lf = easy.getDeclaredField("level");
                lf.setAccessible(true);
                lf.setInt(null, 0);
            } catch (Throwable ignored) {
            }
            cbLog("probe", "EasyLog level forced to 0", null);
        } catch (Throwable t) {
            cbLog("probe", "EasyLog hook failed", t);
        }

        // 2) vivo.util.VLog -> file
        try {
            Class<?> vlog = Class.forName("vivo.util.VLog", false, cl);
            int n = 0;
            for (final java.lang.reflect.Method m : vlog.getDeclaredMethods()) {
                String name = m.getName();
                if (!("v".equals(name) || "d".equals(name) || "i".equals(name)
                        || "w".equals(name) || "e".equals(name) || "wtf".equals(name))) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length < 2 || ps[0] != String.class || ps[1] != String.class) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Throwable th = (p.args.length > 2 && p.args[2] instanceof Throwable)
                                    ? (Throwable) p.args[2] : null;
                            cbLog(String.valueOf(p.args[0]), String.valueOf(p.args[1]), th);
                        } catch (Throwable ignored) {
                        }
                    }
                });
                n++;
            }
            cbLog("probe", "VLog hooks attached: " + n, null);
        } catch (Throwable t) {
            cbLog("probe", "VLog hook failed", t);
        }

        // 3) platform (vivo TEE) cipher availability / instance creation
        try {
            Class<?> ndb = Class.forName("com.vivo.handoff.core.nd.b", false, cl);
            XposedBridge.hookAllMethods(ndb, "q", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    cbLog("probe", "nd.b.q() platformCipherSupported=" + p.getResult(), null);
                }
            });
            cbLog("probe", "nd.b.q hooked", null);
        } catch (Throwable t) {
            cbLog("probe", "nd.b.q hook failed", t);
        }
        try {
            Class<?> skc = Class.forName("com.vivo.seckeysdk.SecurityKeyCipher", false, cl);
            XposedBridge.hookAllMethods(skc, "getInstance", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    cbLog("probe", "SecurityKeyCipher.getInstance -> " + p.getResult(), null);
                }
            });
            cbLog("probe", "SecurityKeyCipher hooked", null);
        } catch (Throwable t) {
            cbLog("probe", "SecurityKeyCipher hook failed", t);
        }

        // 4) optional experiment: pretend the DL cipher node is ready.
        //    Marker file files/cb_fake_node switches it on. The vivo TEE (SecTee HAL) is
        //    missing on this port, so the node can never be created (err=189 / status 228).
        try {
            File marker = new File(dataDir, "files/cb_fake_node");
            if (marker.exists()) {
                Class<?> m5 = Class.forName("com.vivo.handoff.core.j5.m", false, cl);
                XposedBridge.hookAllMethods(m5, "d", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        cbLog("probe", "FAKE node-ready: j5.m.d() returns 1", null);
                        p.setResult(Integer.valueOf(1));
                    }
                });
                cbLog("probe", "FAKE node-ready hook attached (cb_fake_node present)", null);
            } else {
                cbLog("probe", "fake node-ready disabled (no cb_fake_node)", null);
            }
        } catch (Throwable t) {
            cbLog("probe", "fake node-ready hook failed", t);
        }
    }

    /**
     * SmartKey bridge, caller side (logs\101).
     *
     * VivoWMPHook (system_server) turns "screen off + long press volume-down" into
     *   startService(act=vivo.action.ACTION_THE_KEY_TO_START_FUNCTIONS, keycode=24,
     *                type=longpressvolume)  ->  com.vivo.SmartKey/MyService
     * MyService then reads the saved function (SharedPreferences "smartkey" /
     * smartkey_last_saved_function; 1 = flashlight) and starts an explicit service:
     *   act=com.vivo.flashlight.ACTION_OPEN_FLASHLIGHT
     *   pkg=com.vivo.daemonService cmp=com.vivo.daemonService/.flashlight.VivoFlashlightService
     * That package does not exist on this ROM ("not found" in logcat, logs\101), so the key does
     * nothing. SmartKey itself cannot use the camera (no CAMERA permission, app-op ignore).
     *
     * Fix: intercept ContextImpl.startService() for that package/action and broadcast to SystemUI,
     * which has CAMERA granted + app-op "foreground" and flips the torch there. The original call
     * is skipped (result null); MyService ignores the return value.
     *
     * cfg: sktorch=1 (0 = off), sktorchlog=1
     */
    private void hookSmartKeyTorch(ClassLoader cl) {
        if (!"1".equals(cfg().get("sktorch"))) {
            log("smartkey: torch bridge disabled by cfg sktorch");
            return;
        }
        Class<?> ctxImpl;
        try {
            ctxImpl = Class.forName("android.app.ContextImpl", false, cl);
        } catch (Throwable t) {
            log("smartkey: ContextImpl not found: " + t);
            return;
        }
        int n = 0;
        for (final java.lang.reflect.Method m : ctxImpl.getDeclaredMethods()) {
            if (!"startService".equals(m.getName())) {
                continue;
            }
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args == null || p.args.length < 1 || !(p.args[0] instanceof Intent)) {
                        return;
                    }
                    Intent it = (Intent) p.args[0];
                    String pkg = it.getPackage();
                    String act = it.getAction();
                    ComponentName cn = it.getComponent();
                    boolean hit = PKG_VIVO_DAEMON.equals(pkg)
                            || (cn != null && PKG_VIVO_DAEMON.equals(cn.getPackageName()))
                            || (act != null && act.startsWith("com.vivo.flashlight."));
                    if (!hit) {
                        return;
                    }
                    p.setResult(null);   // skip the doomed startService()
                    try {
                        Context ctx = (Context) p.thisObject;   // ContextImpl is a Context
                        Intent b = new Intent(ACTION_TORCH);
                        b.setPackage(PKG_SYSTEMUI);
                        ctx.sendBroadcast(b);
                        if ("1".equals(cfg().get("sktorchlog"))) {
                            log("smartkey: " + act + " -> torch broadcast (was " + cn + ")");
                        }
                    } catch (Throwable t) {
                        log("smartkey: torch broadcast failed: " + t);
                    }
                }
            });
            n++;
        }
        log("smartkey: hooked " + n + " startService method(s)");
    }

    /**
     * SystemUI side of the SmartKey torch bridge (logs\101): register a receiver for ACTION_TORCH
     * and flip the torch of the first camera that reports a flash unit. Torch state is tracked by
     * CameraManager.registerTorchCallback(), so the built-in QS tile stays in sync.
     *
     * cfg: sktorch=1 (0 = off), sktorchlog=1
     */
    private static volatile CameraManager torchCm;
    private static volatile String torchId;
    private static volatile boolean torchOn;
    private static volatile boolean torchReady;
    private static volatile boolean torchInstalled;

    private void hookTorchBridge(ClassLoader cl) {
        if (!"1".equals(cfg().get("sktorch"))) {
            log("systemui: torch bridge disabled by cfg sktorch");
            return;
        }
        final Class<?> atCls;
        try {
            atCls = Class.forName("android.app.ActivityThread", false, cl);
        } catch (Throwable t) {
            log("systemui: ActivityThread not found: " + t);
            return;
        }
        // The module is loaded from inside handleBindApplication, so an after-hook on it does not
        // run for the current bind. Hook Application.onCreate (runs right after) and register the
        // receiver with the real app context there: the system context belongs to package
        // "android" and AMS rejects registerReceiver() with it.
        try {
            Class<?> appCls = Class.forName("android.app.Application", false, cl);
            XposedBridge.hookAllMethods(appCls, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (torchInstalled) {
                        return;
                    }
                    if (p.thisObject instanceof Context) {
                        installTorchBridge((Context) p.thisObject);
                    }
                }
            });
        } catch (Throwable t) {
            log("systemui: Application.onCreate hook -> " + t);
        }
        // Early best effort: the system context is already alive and can reach the camera manager,
        // so the torch state can be tracked before the app context exists.
        try {
            Object at = XposedHelpers.callStaticMethod(atCls, "currentActivityThread");
            Object sys = at == null ? null : XposedHelpers.callMethod(at, "getSystemContext");
            if (sys instanceof Context) {
                installTorchBridge((Context) sys);
            }
        } catch (Throwable t) {
            log("systemui: immediate context -> " + t);
        }
        log("systemui: torch bridge armed, installed=" + torchInstalled);
    }

    /** Find the camera with a flash unit and keep torchOn in sync (QS tile included). */
    private void ensureTorch(Context ctx) {
        if (torchReady) {
            return;
        }
        CameraManager cm;
        try {
            cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        } catch (Throwable t) {
            log("systemui: CameraManager -> " + t);
            return;
        }
        if (cm == null) {
            log("systemui: no CameraManager");
            return;
        }
        String id = null;
        try {
            for (String s : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(s);
                if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    id = s;
                    break;
                }
            }
        } catch (Throwable t) {
            log("systemui: camera probe -> " + t);
        }
        if (id == null) {
            log("systemui: no camera with flash unit");
            return;
        }
        torchCm = cm;
        torchId = id;
        torchReady = true;
        try {
            cm.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cameraId != null && cameraId.equals(torchId)) {
                        torchOn = enabled;
                        if ("1".equals(cfg().get("sktorchlog"))) {
                            log("torch: state -> " + enabled);
                        }
                    }
                }
            }, main());
        } catch (Throwable t) {
            log("systemui: registerTorchCallback -> " + t);
        }
        log("systemui: torch camera ready (id " + id + ")");
    }

    private void installTorchBridge(final Context ctx) {
        ensureTorch(ctx);
        if (!torchReady || torchInstalled) {
            return;
        }
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    final boolean target = !torchOn;
                    final CameraManager cm2 = torchCm;
                    final String cid = torchId;
                    if ("1".equals(cfg().get("sktorchlog"))) {
                        log("torch: toggle " + torchOn + " -> " + target + " (camera " + cid + ")");
                    }
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                cm2.setTorchMode(cid, target);
                            } catch (Throwable t) {
                                log("torch: setTorchMode(" + target + ") failed: " + t);
                            }
                        }
                    }, "multifix-torch").start();
                }
            };
            ctx.registerReceiver(r, new IntentFilter(ACTION_TORCH), null, main(),
                    Context.RECEIVER_EXPORTED);
            torchInstalled = true;
            log("systemui: torch bridge installed (camera " + torchId + ")");
        } catch (Throwable t) {
            log("systemui: registerReceiver -> " + t);
        }
    }

    /**
     * com.vivo.vtouch ("Scan") crash right after the user agreement is accepted (logs\97).
     *
     * The app registers a receiver from a thread pool with no receiver flags:
     *   ContextImpl.registerReceiver(receiver, filter)
     *     -> ContextImpl.registerReceiverInternal(receiver, userId, filter, permission, handler, context, 0)
     *     -> IActivityManager.registerReceiverWithFeature(... flags=0 ...)
     * Android 14+ AMS rejects that for non-system broadcasts:
     *   SecurityException: callerPackage:com.vivo.vtouch,
     *     action:{com.vivo.domainsync.action.DOMAINS_UPDATE}:
     *     One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED should be specified ...
     * The registration happens on a pool thread without try/catch, so the exception kills the process.
     *
     * Fix: when flags == 0, pad it with RECEIVER_EXPORTED (2, the pre-Android-14 implicit default),
     * so the receiver keeps exactly the old (permissive) behaviour. Calls that already carry flags
     * are left untouched.
     *
     * Verified framework signature on this ROM (dexdump of /system/framework/framework.jar):
     *   (Landroid/content/BroadcastReceiver;ILandroid/content/IntentFilter;Ljava/lang/String;
     *    Landroid/os/Handler;Landroid/content/Context;I)Landroid/content/Intent;
     * => the flags int is the LAST int parameter (index 6); index 1 is userId and must not be touched.
     *
     * cfg: vtfix=1 (0 = off), vtlog=1
     */
    private void hookReceiverFlags(ClassLoader cl) {
        hookReceiverFlagsFor(cl, "vtouch", "vtfix", "vtlog");
    }

    /**
     * 通用版：给 {@code who} 这个进程补 receiver flags（vtouch = com.vivo.vtouch，logs\98；
     * safecenter = com.vivo.safecenter，DomainHelper.init 同样的老写法）。
     *
     * @param fixKey cfg 开关（默认 1）；@param logKey 每条命中打日志的开关
     */
    private void hookReceiverFlagsFor(ClassLoader cl, String who, String fixKey, String logKey) {
        if (!"1".equals(cfg().get(fixKey))) {
            log(who + ": disabled by cfg " + fixKey);
            return;
        }
        Class<?> ctxImpl;
        try {
            ctxImpl = Class.forName("android.app.ContextImpl", false, cl);
        } catch (Throwable t) {
            log(who + ": ContextImpl not found: " + t);
            return;
        }
        java.lang.reflect.Method[] ms = ctxImpl.getDeclaredMethods();
        int hooked = 0;
        for (int i = 0; i < ms.length; i++) {
            final java.lang.reflect.Method m = ms[i];
            if (!"registerReceiverInternal".equals(m.getName())) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            int fi = -1;
            for (int p = 0; p < pts.length; p++) {
                if (pts[p] == int.class) {
                    fi = p;   // keep the last int: that is flags, never userId
                }
            }
            if (fi < 0) {
                continue;
            }
            final int flagsIdx = fi;
            final String sig = m.toGenericString();
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object v = param.args[flagsIdx];
                        if (!(v instanceof Integer) || ((Integer) v).intValue() != 0) {
                            return;
                        }
                        param.args[flagsIdx] = Integer.valueOf(2);  // RECEIVER_EXPORTED
                        if ("1".equals(cfg().get(logKey))) {
                            log(who + ": registerReceiver flags 0 -> RECEIVER_EXPORTED" + vtFilterDesc(param.args));
                        }
                    }
                });
                hooked++;
                log(who + ": hooked registerReceiverInternal flagsIdx=" + flagsIdx + " sig=" + sig);
            } catch (Throwable t) {
                log(who + ": hook failed " + sig + " : " + t);
            }
        }
        log(who + ": registerReceiverInternal hooks=" + hooked);
    }

    /** " [action=..., ...]" for the IntentFilter in the hook args (diagnostics only). */
    private static String vtFilterDesc(Object[] args) {
        for (int k = 0; k < args.length; k++) {
            if (args[k] instanceof android.content.IntentFilter) {
                android.content.IntentFilter f = (android.content.IntentFilter) args[k];
                StringBuilder sb = new StringBuilder(" actions=");
                int n = f.countActions();
                for (int a = 0; a < n; a++) {
                    sb.append(a == 0 ? "" : ",").append(f.getAction(a));
                }
                return sb.toString();
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 诊断用（logs\99）：vtouch 相机为什么黑屏。cfg: vtdiag=1
    // 日志写 /data/local/tmp/vtdiag/vtouch.log（logd 有 250 行/秒的进程限速，
    // 该 App 自己刷 VivoJsonResourceManager 把我们的 logcat 全挤掉了）。
    // ------------------------------------------------------------------

    private static volatile File vtDiagFile;

    private static void vtd(String msg) {
        File f = vtDiagFile;
        String line;
        try {
            line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                    + " [" + android.os.Process.myPid() + "/" + Thread.currentThread().getName() + "] " + msg;
        } catch (Throwable t) {
            line = msg;
        }
        XposedBridge.log(TAG + ": " + line);
        try {
            android.util.Log.i(TAG, line);
        } catch (Throwable ignored) {
        }
        if (f == null) {
            return;
        }
        FileWriter fw = null;
        try {
            fw = new FileWriter(f, true);
            fw.write(line + "\n");
        } catch (Throwable ignored) {
        } finally {
            if (fw != null) {
                try {
                    fw.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String vtShort(Object o) {
        String s;
        try {
            s = String.valueOf(o);
        } catch (Throwable t) {
            s = "?";
        }
        return s.length() > 100 ? s.substring(0, 100) + "..." : s;
    }

    private void hookCameraDiag(ClassLoader cl) {
        try {
            Class<?> cm = Class.forName("android.hardware.camera2.CameraManager", false, cl);
            int n = 0;
            for (final java.lang.reflect.Method m : cm.getDeclaredMethods()) {
                String name = m.getName();
                if (!("openCamera".equals(name) || "getCameraIdList".equals(name)
                        || "getCameraCharacteristics".equals(name) || "setTorchMode".equals(name))) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < p.args.length; i++) {
                                sb.append(i == 0 ? "" : ", ").append(vtShort(p.args[i]));
                            }
                            vtd("CM." + m.getName() + "(" + sb + ")");
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (p.getThrowable() != null) {
                                vtd("CM." + m.getName() + " THROW " + p.getThrowable());
                            } else {
                                vtd("CM." + m.getName() + " ok -> " + vtShort(p.getResult()));
                            }
                        }
                    });
                    n++;
                } catch (Throwable t) {
                    vtd("hook " + m + " failed: " + t);
                }
            }
            vtd("CameraManager hooks=" + n);
        } catch (Throwable t) {
            vtd("CameraManager diag failed: " + t);
        }

        // 应用侧相机组件：只挂名字里带 open/preOpen/config 的方法，避免刷屏
        try {
            Class<?> c = XposedHelpers.findClass("com.vivo.camerascan.components.camera.CameraComponentAPI2", cl);
            int n = 0;
            for (final java.lang.reflect.Method m : c.getDeclaredMethods()) {
                String name = m.getName();
                if (!(name.contains("openCamera") || name.contains("preOpenCamera")
                        || name.contains("configAndOpenCamera") || name.contains("startPreview"))) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            vtd("API2." + m.getName() + " args=" + p.args.length);
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (p.getThrowable() != null) {
                                vtd("API2." + m.getName() + " THROW " + p.getThrowable());
                            } else {
                                vtd("API2." + m.getName() + " ok");
                            }
                        }
                    });
                    n++;
                } catch (Throwable t) {
                    vtd("hook api2 " + m + " failed: " + t);
                }
            }
            vtd("CameraComponentAPI2 hooks=" + n);
        } catch (Throwable t) {
            vtd("CameraComponentAPI2 diag failed: " + t);
        }

        // 应用自己的日志（com.vivo.camerascan.utils.h）转存到 diag 文件，避开 logd 限速
        try {
            Class<?> lg = XposedHelpers.findClass("com.vivo.camerascan.utils.h", cl);
            int n = 0;
            for (final java.lang.reflect.Method m : lg.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                if (m.getParameterTypes().length < 2
                        || m.getParameterTypes()[0] != String.class
                        || m.getParameterTypes()[1] != String.class) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            if (p.args.length >= 2) {
                                vtd("APP." + m.getName() + " " + p.args[0] + ": " + p.args[1]);
                            }
                        }
                    });
                    n++;
                } catch (Throwable ignored) {
                }
            }
            vtd("app logger hooks=" + n);
        } catch (Throwable t) {
            vtd("app logger diag failed: " + t);
        }

        // vivo 私有 CameraCharacteristics key：本机 vendor HAL 没有这些 metadata（返回 null）
        try {
            Class<?> cc = Class.forName("android.hardware.camera2.CameraCharacteristics", false, cl);
            final java.lang.reflect.Method g = cc.getMethod("get",
                    Class.forName("android.hardware.camera2.CameraCharacteristics$Key", false, cl));
            XposedBridge.hookMethod(g, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.getResult() != null) {
                        return;
                    }
                    vtd("CC.get NULL for key: " + vtKeyName(p.args[0]));
                }
            });
            vtd("CameraCharacteristics.get hooked");
        } catch (Throwable t) {
            vtd("CameraCharacteristics diag failed: " + t);
        }

        // o4.b = Camera2Manager：G0 = openDriver(选 id), F0 = openCamera
        try {
            Class<?> ob = XposedHelpers.findClass("o4.b", cl);
            for (final java.lang.reflect.Method m : ob.getDeclaredMethods()) {
                String name = m.getName();
                if (!"G0".equals(name) && !"F0".equals(name) && !"E0".equals(name)) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        vtd("CAM2." + m.getName() + " enter");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        if (p.getThrowable() != null) {
                            vtd("CAM2." + m.getName() + " THROW " + p.getThrowable());
                        } else {
                            vtd("CAM2." + m.getName() + " returned");
                        }
                    }
                });
            }
            vtd("Camera2Manager(o4.b) hooked");
        } catch (Throwable t) {
            vtd("o4.b diag failed: " + t);
        }
    }

    // ------------------------------------------------------------------
    // com.vivo.vtouch 相机黑屏的真修法（logs\99）
    //
    // 该 App 依赖 vivo 私有 CameraCharacteristics 元数据（几十个 com.vivo.* / vivo.* key），
    // 目标设备的 vendor 相机 HAL 与供体不同，这些 vendor tag 全都没有：
    //   cameraCharacteristics.get(Key) 抛
    //   IllegalArgumentException: Could not find tag for key 'com.vivo.chi.override.CameraType'
    //   -> o4.b.G0()（Camera2Manager.openDriver）catch 住直接 return
    //   -> 永远不调 CameraManager.openCamera() -> 预览黑屏（dumpsys media.camera 里没有 conntct）。
    //
    // 修法：给 get() 包一层；只有抛这个 "Could not find tag" 异常时才按 key 的类型返回默认值
    // （CameraType 返回 "Master"，byte[] 返回空数组，数值返回 0），其它异常照旧抛出。
    // ------------------------------------------------------------------
    private void hookCameraVendorTags(ClassLoader cl) {
        if (!"1".equals(cfg().get("vtcam"))) {
            log("vtouch: camera vendor-tag fix disabled by cfg");
            return;
        }
        int hooked = 0;
        for (int i = 0; i < VT_CAMERA_TAG_CLASSES.length; i++) {
            Class<?> c;
            try {
                c = Class.forName(VT_CAMERA_TAG_CLASSES[i], false, cl);
            } catch (Throwable t) {
                log("vtouch: no class " + VT_CAMERA_TAG_CLASSES[i] + ": " + t);
                continue;
            }
            for (final java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!"get".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length != 1 || !pts[0].getName().endsWith("$Key")) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                p.setResult(XposedBridge.invokeOriginalMethod(p.method, p.thisObject, p.args));
                            } catch (Throwable e) {
                                // invokeOriginalMethod 会把目标异常包成 InvocationTargetException
                                Throwable cause = e;
                                if (cause instanceof java.lang.reflect.InvocationTargetException
                                        && cause.getCause() != null) {
                                    cause = cause.getCause();
                                }
                                String msg = String.valueOf(cause.getMessage());
                                if (!(cause instanceof IllegalArgumentException)
                                        || msg.indexOf("Could not find tag for key") < 0) {
                                    p.setThrowable(e);
                                    return;
                                }
                                String name = vtTagName(msg);
                                Object def = vtTagDefault(p.args[0], name);
                                if (def == null) {
                                    p.setThrowable(e);
                                    return;
                                }
                                log("vtouch: camera tag missing '" + name + "' -> default " + vtShort(def));
                                p.setResult(def);
                            }
                        }
                    });
                    hooked++;
                } catch (Throwable t) {
                    log("vtouch: hook camera tag " + m + " failed: " + t);
                }
            }
        }
        log("vtouch: camera vendor-tag hooks=" + hooked);
    }

    private static final String[] VT_CAMERA_TAG_CLASSES = new String[]{
            "android.hardware.camera2.CameraCharacteristics",
            "android.hardware.camera2.impl.CameraMetadataNative"
    };

    /** 从 "Could not find tag for key 'xxx'" 里取 key 名。 */
    private static String vtTagName(String msg) {
        int a = msg.indexOf('\'');
        int b = msg.lastIndexOf('\'');
        if (a >= 0 && b > a) {
            return msg.substring(a + 1, b);
        }
        return msg;
    }

    private static Object vtTagDefault(Object key, String name) {
        if (name == null) {
            return null;
        }
        if (name.contains("CameraType")) {
            return "Master".getBytes();
        }
        Class<?> t = vtKeyType(key);
        if (t == null) {
            return null;
        }
        if (t == byte[].class) {
            return new byte[0];
        }
        if (t == int[].class) {
            return new int[0];
        }
        if (t == float[].class) {
            return new float[0];
        }
        if (t == long[].class) {
            return new long[0];
        }
        if (t == Integer.class || t == int.class) {
            return Integer.valueOf(0);
        }
        if (t == Float.class || t == float.class) {
            return Float.valueOf(0f);
        }
        if (t == Byte.class || t == byte.class) {
            return Byte.valueOf((byte) 0);
        }
        if (t == Long.class || t == long.class) {
            return Long.valueOf(0L);
        }
        if (t == String.class) {
            return "";
        }
        return null;
    }

    /** 读 Key 对象的类型（mType / mKeyType 字段），读不到返回 null。 */
    private static Class<?> vtKeyType(Object key) {
        if (key == null) {
            return null;
        }
        Object v = vtField(key, new String[]{"mType", "mKeyType", "type"});
        return v instanceof Class ? (Class<?>) v : null;
    }

    private static Object vtField(Object obj, String[] names) {
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            for (int i = 0; i < names.length; i++) {
                try {
                    java.lang.reflect.Field f = c.getDeclaredField(names[i]);
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static String vtKeyName(Object key) {
        if (key == null) {
            return "null";
        }
        Object v = vtField(key, new String[]{"mName", "mKey", "name"});
        return v == null ? String.valueOf(key) : String.valueOf(v);
    }

    /**
     * Targeted guard for "apps get force-stopped every few minutes" (logs\94 / 95 / 96).
     *
     * What the device actually does (measured, not guessed):
     *   com.vivo.pem (PowerEffectManager, uid 1000) calls the SPS kill API
     *     com.sp.sdk.SpServiceProxy.killPackage -> ... -> e0.b.f0(SpCallerRecord, pkg, reason, uid, ...)
     *   with caller record "callingPkgName: com.vivo.pem", reason "com.vivo.pem", every ~5 min.
     *   sps then executes it in its :rms process through
     *     s2.a.u()/s2.a.b() -> IActivityManager.forceStopPackageWithoutCancelNotification
     *   which is why AMS am_kill shows reason "forceStopPackageByUid 1000pid <pid>".
     *   The native RMS paths (g.a0.i / g.a0.t / IRM) are *not* used here.
     *
     * So the discriminator is the caller of the SPS API:
     *   - com.vivo.pem            -> periodic power-driven kill, block
     *   - launcher / systemui / ... -> user actions such as "swipe up to end app", pass
     *
     * cfg:  spkill=0 off | 1 guard (default) | 2 log-only
     *       spkillblock=<comma separated caller packages to block>  default "com.vivo.pem"
     *       spkillreason=<comma separated reasons to block>          default "" (none)
     *       spkilllog=0/1 log low level kill attempts (default 1)
     *   lafix.cfg is re-read on mtime change, no restart needed.
     */
    private void hookSpsKill(ClassLoader cl) {
        String mode = cfg().get("spkill");
        if (mode == null || "0".equals(mode)) {
            log("spkill: disabled by cfg");
            return;
        }
        int n = 0;
        n += hookSpsSpsKill(cl);
        n += hookSpsStub(cl);
        for (String cn : new String[]{"com.vivo.nrms.action.i", "com.vivo.nrms.action.j",
                "com.vivo.nrms.action.l", "com.vivo.nrms.action.p"}) {
            n += hookSpsAction(cl, cn);
        }
        // Instrumentation only (never blocks): shows any other kill route.
        n += hookSpsBlock(cl, "g.a0", "i");
        n += hookSpsBlock(cl, "g.a0", "t");
        n += hookSpsLog(cl, "s2.a", "o");
        n += hookSpsLog(cl, "s2.a", "b");
        n += hookSpsLog(cl, "s2.a", "u");
        n += hookSpsBlock(cl, "com.vivo.rms.sdk.RMProxy", "killProcess");
        n += hookSpsBlock(cl, "com.vivo.rms.sdk.RMProxy", "stopPackage");
        n += hookSpsLog(cl, "com.sp.sdk.ams.SpKillPackageHelper", "doKillPackage");
        n += hookSpsLog(cl, "com.sp.sdk.ams.SpKillPackageHelper", "doKillPackageInSP");
        n += hookSpsLog(cl, "com.sp.sdk.ams.SpKillPackageHelper", "forceStopPackage");
        log("spkill: guard ready, hooks=" + n + " mode=" + mode
                + " blockCallers=" + cfg().get("spkillblock")
                + " blockReasons=" + cfg().get("spkillreason"));
    }

    /**
     * Diagnostics only: the SPS service implementation (g.n0) -- logs every recents/task removal
     * and kill request that actually reaches sps over binder.
     */
    private int hookSpsStub(ClassLoader cl) {
        int hits = 0;
        try {
            Class<?> c = XposedHelpers.findClass("g.n0", cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                String n = m.getName();
                if (!n.startsWith("removeTask") && !n.equals("speedUp") && !n.equals("killPackage")) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        log("spkill/stub: " + param.method.getName() + " caller=" + spsArg(param.args[0])
                                + " args=" + spsArgs(param.args) + " " + spsCaller());
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        log("spkill/stub: " + param.method.getName() + " -> " + spsArg(param.getResult()));
                    }
                });
                hits++;
            }
        } catch (Throwable t) {
            log("spkill: g.n0 -> " + t);
        }
        return hits;
    }

    /**
     * The SPS kill API that other components call through binder:
     * com.sp.sdk.SpServiceProxy.killPackage -> ... -> e0.b.f0(SpCallerRecord, pkg, reason, uid, ...).
     * The SpCallerRecord names the real caller -- that is what we filter on.
     */
    private int hookSpsSpsKill(ClassLoader cl) {
        int hits = 0;
        try {
            Class<?> c = XposedHelpers.findClass("e0.b", cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!"f0".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 4 || !"com.sp.sdk.SpCallerRecord".equals(pt[0].getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String callerPkg = "?";
                        int callerUid = -1;
                        int callerPid = -1;
                        try {
                            Object rec = param.args[0];
                            callerPkg = String.valueOf(XposedHelpers.getObjectField(rec, "callingPkgName"));
                            callerUid = XposedHelpers.getIntField(rec, "callingUid");
                            callerPid = XposedHelpers.getIntField(rec, "callingPid");
                        } catch (Throwable ignored) {
                        }
                        String pkg = spsArg(param.args[1]);
                        String reason = spsArg(param.args[2]);
                        boolean block = "1".equals(cfg().get("spkill"))
                                && (spsListContains("spkillblock", callerPkg)
                                || spsListContains("spkillreason", reason));
                        log("spkill/sps: caller=" + callerPkg + "(" + callerUid + "/" + callerPid + ")"
                                + " pkg=" + pkg + " reason=" + reason
                                + " thread=" + Thread.currentThread().getName()
                                + (block ? " -> BLOCKED" : " -> pass"));
                        if (block) {
                            param.setResult(null);
                        }
                    }
                });
                hits++;
            }
            if (hits == 0) {
                log("spkill: e0.b.f0 not found");
            }
        } catch (Throwable t) {
            log("spkill: e0.b.f0 -> " + t);
        }
        return hits;
    }

    /** Log com.vivo.nrms.action.<cls>.c(List,List); blocks only reasons listed in spkillreason. */
    private int hookSpsAction(ClassLoader cl, String cn) {
        int hits = 0;
        try {
            Class<?> c = XposedHelpers.findClass(cn, cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!"c".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != java.util.List.class) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String cls = param.method.getDeclaringClass().getSimpleName();
                        String reason = spsActionReason(param.thisObject);
                        boolean quick = Thread.currentThread().getName().contains("quick");
                        boolean block = "1".equals(cfg().get("spkill"))
                                && ((quick && "1".equals(cfg().get("spkillquick")))
                                || spsListContains("spkillreason", reason));
                        log("spkill/action: " + cls + " reason=" + reason
                                + " feature=" + spsActionFeature(param.thisObject)
                                + " thread=" + Thread.currentThread().getName()
                                + " targets=" + spsTargets(param.args)
                                + (block ? " -> BLOCKED" : " -> pass"));
                        if (block) {
                            param.setResult(null);
                        }
                    }
                });
                hits++;
            }
        } catch (Throwable t) {
            log("spkill: action " + cn + " -> " + t);
        }
        return hits;
    }

    /** Log-only hook on a kill routine; never changes behaviour. */
    private int hookSpsLog(ClassLoader cl, String cn, String mn) {
        int hits = 0;
        try {
            Class<?> c = XposedHelpers.findClass(cn, cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!mn.equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!"1".equals(cfg().get("spkilllog"))) {
                            return;
                        }
                        log("spkill/low: " + param.method.getDeclaringClass().getName()
                                + "." + param.method.getName()
                                + " thread=" + Thread.currentThread().getName()
                                + " " + spsCaller()
                                + " args=" + spsArgs(param.args));
                    }
                });
                hits++;
            }
        } catch (Throwable t) {
            log("spkill: log " + cn + "." + mn + " -> " + t);
        }
        return hits;
    }

    /**
     * 2026-11-22: RMS 低内存路径的「可拦截」版本。
     * 实测原神每 ~5 分钟被 com.vivo.rms.sdk.RMProxy.killProcess(pids, uids, "low memory", false)
     * 强杀（AMS 理由 forceStopPackageByUid 1000pid <sps pid>），而 pem 那条已被 e0.b.f0 拦下。
     * 这里按 spkillreason 命中即 setResult(null) 拦下；lmkd 的内核回收不受影响。
     */
    private int hookSpsBlock(ClassLoader cl, String cn, String mn) {
        int hits = 0;
        try {
            Class<?> c = XposedHelpers.findClass(cn, cl);
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!mn.equals(m.getName())) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        String reason = "";
                        for (Object o : param.args) {
                            if (o instanceof String) {
                                reason = (String) o;
                                break;
                            }
                        }
                        boolean quick = Thread.currentThread().getName().contains("quick");
                        boolean block = "1".equals(cfg().get("spkill"))
                                && ((quick && "1".equals(cfg().get("spkillquick")))
                                || (!reason.isEmpty() && spsListContains("spkillreason", reason)));
                        if ("1".equals(cfg().get("spkilllog")) || block) {
                            log("spkill/block: " + param.method.getDeclaringClass().getName()
                                    + "." + param.method.getName()
                                    + " thread=" + Thread.currentThread().getName()
                                    + " " + spsCaller()
                                    + " reason=" + reason
                                    + " args=" + spsArgs(param.args)
                                    + (block ? " -> BLOCKED" : " -> pass"));
                        }
                        if (block) {
                            try {
                                param.setResult(null);
                            } catch (Throwable ignored) {
                                param.setResult(0);
                            }
                        }
                    }
                });
                hits++;
            }
        } catch (Throwable t) {
            log("spkill: block " + cn + "." + mn + " -> " + t);
        }
        return hits;
    }

    private static String spsActionReason(Object action) {
        try {
            Object owner = XposedHelpers.getObjectField(action, "f618b");
            Object r = XposedHelpers.getObjectField(owner, "f642f");
            return r == null ? "" : String.valueOf(r);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String spsActionFeature(Object action) {
        try {
            Object owner = XposedHelpers.getObjectField(action, "f618b");
            return String.valueOf(XposedHelpers.getObjectField(owner, "f640d"));
        } catch (Throwable t) {
            return "?";
        }
    }

    /** cfg value is a comma separated list; true if value is in it (case insensitive). */
    private static boolean spsListContains(String cfgKey, String value) {
        if (value == null) {
            return false;
        }
        String list = cfg().get(cfgKey);
        if (list == null || list.trim().isEmpty()) {
            return false;
        }
        String v = value.trim().toLowerCase(Locale.US);
        for (String s : list.split(",")) {
            if (!s.trim().isEmpty() && s.trim().toLowerCase(Locale.US).equals(v)) {
                return true;
            }
        }
        return false;
    }

    private static String spsCaller() {
        try {
            return "binderCaller=" + android.os.Binder.getCallingUid() + "/" + android.os.Binder.getCallingPid();
        } catch (Throwable t) {
            return "binderCaller=?";
        }
    }

    private static String spsTargets(Object[] args) {
        if (args == null || args.length == 0) {
            return "-";
        }
        return spsShort(spsArgs(args));
    }

    private static String spsArgs(Object[] args) {
        if (args == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(spsArg(args[i]));
        }
        return sb.toString();
    }

    private static String spsArg(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof int[]) {
            return "int[" + ((int[]) o).length + "]";
        }
        if (o instanceof Object[]) {
            return "obj[" + ((Object[]) o).length + "]";
        }
        if (o instanceof java.util.List) {
            java.util.List<?> l = (java.util.List<?>) o;
            return "list[" + l.size() + "]";
        }
        return String.valueOf(o);
    }

    private static String spsShort(String s) {
        if (s == null) {
            return "-";
        }
        return s.length() <= 240 ? s : s.substring(0, 240) + "...";
    }



    /** 鍙娴嬶細鍙充笅瑙掑瑙掓粦鍏ワ紙GlobalGesture 鍖哄煙锛夎繖鏉￠摼璺蛋鍒板摢涓€姝ャ€?*/
    private void hookGestureProbe(ClassLoader cl) {
        final String G = "com.android.wm.shell.vivomultitask.VivoMultiTaskGestureHelper";
        try {
            XposedHelpers.findAndHookMethod(G, cl, "isSupportSlideEnterMultiTask", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    glog("gesture: isSupportSlideEnterMultiTask=" + param.getResult());
                }
            });
            XposedHelpers.findAndHookMethod(G, cl, "onSlideEnterDown", int.class, int.class,
                    android.view.MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object o = param.thisObject;
                                Object c = XposedHelpers.getObjectField(o, "mMultiTaskCoordinator");
                                glog("gesture: Down x=" + param.args[0] + " y=" + param.args[1]
                                        + " support=" + XposedHelpers.getBooleanField(o, "mSupportSlideEnter")
                                        + " statusBar=" + XposedHelpers.getBooleanField(o, "mStatusBarShow")
                                        + " shield=" + XposedHelpers.getBooleanField(o, "mShouldShieldGesture")
                                        + " fold=" + XposedHelpers.callMethod(c, "getFoldState")
                                        + " inMode=" + XposedHelpers.callMethod(c, "isInVivoMultiTaskMode")
                                        + " locked=" + XposedHelpers.callMethod(o, "isScreenLocked")
                                        + " setup=" + XposedHelpers.callMethod(o, "inSetupWizard", true));
                            } catch (Throwable t) {
                                glog("gesture: Down log failed " + t);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(G, cl, "onSlideEnterMove", int.class, int.class,
                    float.class, long.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            glog("gesture: onSlideEnterMove");
                        }
                    });
            XposedHelpers.findAndHookMethod(G + "$1", cl, "onServiceConnected",
                    android.content.ComponentName.class, android.os.IBinder.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            glog("gesture: GlobalGestureService connected binder=" + param.args[1]);
                        }
                    });
            XposedHelpers.findAndHookMethod(G, cl, "updateEnterToMultiTaskRegion", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    glog("gesture: updateEnterToMultiTaskRegion called");
                }
            });
            XposedHelpers.findAndHookMethod(G, cl, "onSlideEnterUpOrCancel", int.class,
                    android.view.MotionEvent.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Object o = param.thisObject;
                                glog("gesture: UP action=" + param.args[0]
                                        + " target=" + XposedHelpers.getObjectField(o, "mEnterMultiTaskTarget")
                                        + " attainMax=" + XposedHelpers.getBooleanField(o, "mAttainMaximumForEnterMultiTask")
                                        + " effective=" + XposedHelpers.getBooleanField(o, "mEffectiveEnterToMultitaskGesture")
                                        + " moving=" + XposedHelpers.getBooleanField(o, "mSwipeEnterToMultitaskGestureMoving")
                                        + " scaling=" + XposedHelpers.getBooleanField(o, "mScaling"));
                            } catch (Throwable t) {
                                glog("gesture: UP log failed " + t);
                            }
                        }
                    });
            log("=== systemui: gesture probe armed");
        } catch (Throwable t) {
            log("systemui: gesture probe failed: " + t);
        }
    }

    /**
     * 涓荤獥鍗＄墖鍑犱綍锛氭寜搴旂敤瀹介珮姣旓紝鎶婂崱鐗囬摵婊″彲鐢ㄥ尯鍩燂紙鍙充晶鐣?40px銆佸簳閮ㄧ暀 260px 缁?dock锛夛紝
     * ������?�����������€�������������������������������?
     * ���������€����� VivoMultiTaskPointInfo��UI �����/�€���������€������€���€?
     */
    private void hookWorkbenchCardFit(ClassLoader cl) {
        try {
            Class<?> stateCls = XposedHelpers.findClass(
                    "com.android.wm.shell.vivomultitask.VivoMultiTaskState", cl);
            Class<?> pointInfoCls = XposedHelpers.findClass(
                    "com.android.wm.shell.vivomultitask.vivomultitaskui.VivoMultiTaskPointInfo", cl);
            XC_MethodHook fit = new XC_MethodHook() {
                int logged = 0;

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object pi = fitCard(param.getResult(), param.args[0], pointInfoCls);
                    if (pi != null) {
                        param.setResult(pi);
                        if (logged < 8) {
                            logged++;
                            log("systemui: wbfit(card) -> " + pi);
                        }
                    }
                }
            };
            XposedHelpers.findAndHookMethod(
                    "com.android.wm.shell.vivomultitask.vivomultitaskui.VivoMultiTaskLocationManager",
                    cl, "getMainTaskPointInfoLeftRight", stateCls, boolean.class, fit);
            XposedHelpers.findAndHookMethod(
                    "com.android.wm.shell.vivomultitask.vivomultitaskui.VivoMultiTaskLocationManager",
                    cl, "getMainTaskPointInfoTopBottom", stateCls, boolean.class,
                    new XC_MethodHook() {
                        int logged = 0;

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object pi = fitCard(param.getResult(), param.args[0], pointInfoCls);
                            if (pi != null) {
                                param.setResult(pi);
                                if (logged < 4) {
                                    logged++;
                                    log("systemui: wbfit(card-tb) -> " + pi);
                                }
                            }
                        }
                    });
            log("=== systemui: workbench card-fit armed");
        } catch (Throwable t) {
            log("systemui: hook card-fit failed: " + t);
        }
    }

    private int displayWidthPx() {
        try {
            Object app = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentApplication");
            if (app instanceof android.content.Context) {
                return ((android.content.Context) app).getResources().getDisplayMetrics().widthPixels;
            }
        } catch (Throwable ignored) {
        }
        try {
            return android.content.res.Resources.getSystem().getDisplayMetrics().widthPixels;
        } catch (Throwable t) {
            return 2000;
        }
    }

    private int displayHeightPx() {
        try {
            Object app = XposedHelpers.callStaticMethod(
                    Class.forName("android.app.ActivityThread"), "currentApplication");
            if (app instanceof android.content.Context) {
                return ((android.content.Context) app).getResources().getDisplayMetrics().heightPixels;
            }
        } catch (Throwable ignored) {
        }
        try {
            return android.content.res.Resources.getSystem().getDisplayMetrics().heightPixels;
        } catch (Throwable t) {
            return 3200;
        }
    }

    private Object fitCard(Object pi, Object state, Class<?> pointInfoCls) {
        try {
            if (pi == null || state == null || !"1".equals(cfg().get("wbfit"))
                    || !"1".equals(cfg().get("wbcard"))) {
                return null;
            }
            android.graphics.Point lt = (android.graphics.Point) XposedHelpers.callMethod(pi, "getPointLT");
            android.graphics.Point rt = (android.graphics.Point) XposedHelpers.callMethod(pi, "getPointRT");
            android.graphics.Point rb = (android.graphics.Point) XposedHelpers.callMethod(pi, "getPointRB");
            android.graphics.Point lb = (android.graphics.Point) XposedHelpers.callMethod(pi, "getPointLB");
            if (lt == null || rt == null || rb == null || lb == null) {
                return null;
            }
            // �������������������������/���������?
            if (lt.y != rt.y || lb.y != rb.y || lt.x != lb.x || rt.x != rb.x) {
                return null;
            }
            android.graphics.Rect src = (android.graphics.Rect) XposedHelpers.callMethod(state, "getTopActivityBounds");
            if (src == null || src.width() <= 0 || src.height() <= 0) {
                return null;
            }
            int tw = rt.x - lt.x;
            int th = lb.y - lt.y;
            if (tw <= 0 || th <= 0) {
                return null;
            }
            // 鐩爣锛氫繚鎸佸簲鐢ㄥ楂樻瘮锛屾妸鍗＄墖鏀惧ぇ鍒板彲鐢ㄥ尯鍩燂紙瀹藉害鍒板彸杈圭晫銆侀珮搴﹀埌 dock 涓婃柟锛夛紝
            // ������?����������������€����������������������������€?
            int displayW = displayWidthPx();
            int displayH = displayHeightPx();
            int rightLimit = displayW - 40;
            int bottomLimit = displayH - 260;
            float s = Math.min((rightLimit - lt.x) / (float) src.width(),
                    (bottomLimit - lt.y) / (float) src.height());
            if (s <= 0f) {
                return null;
            }
            int left = lt.x, top = lt.y;
            int right = left + Math.round(src.width() * s);
            int bottom = top + Math.round(src.height() * s);
            int srcW = src.width(), srcH = src.height();
            if (Math.abs(right - left - tw) < 4 && Math.abs(bottom - top - th) < 4) {
                return null; // ����������������€����������
            }
            android.graphics.Point nlt = new android.graphics.Point(left, top);
            android.graphics.Point nrt = new android.graphics.Point(right, top);
            android.graphics.Point nrb = new android.graphics.Point(right, bottom);
            android.graphics.Point nlb = new android.graphics.Point(left, bottom);
            return XposedHelpers.newInstance(pointInfoCls, nlt, nrt, nrb, nlb);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 鍘熷瓙宸ヤ綔鍙般€屼富绐楄鍘嬫墎銆嶏細WMShell 鐢?4 鐐规槧灏勬妸鍏ㄥ睆绐楀彛纭媺杩涘崱鐗囷紝
     * 鍗＄墖瀹介珮姣斿拰搴旂敤绐楀彛涓嶄竴鑷存椂 X/Y 缂╂斁姣斾緥涓嶅悓 鈫?鍐呭鍙樺舰銆?
     * �������������������������������������letterbox����������������?
     * 寮€鍏筹細lafix.cfg 閲?wbfit=0 鍏抽棴锛堥粯璁?1锛夈€?
     */
    private void hookWorkbenchScale(ClassLoader cl) {
        try {
            Class<?> pointInfo = XposedHelpers.findClass(
                    "com.android.wm.shell.vivomultitask.vivomultitaskui.VivoMultiTaskPointInfo", cl);
            XposedHelpers.findAndHookMethod(
                    "com.android.wm.shell.vivomultitask.utils.VivoMultiTaskHelper", cl,
                    "computePointMatrix", android.graphics.Rect.class, pointInfo,
                    new XC_MethodHook() {
                        int logged = 0;

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (!"1".equals(cfg().get("wbfit"))) {
                                    return;
                                }
                                Object res = param.getResult();
                                android.graphics.Rect src = (android.graphics.Rect) param.args[0];
                                if (!(res instanceof float[]) || src == null
                                        || src.width() <= 0 || src.height() <= 0) {
                                    return;
                                }
                                float[] f = (float[]) res;
                                if (Math.abs(f[1]) > 0.001f || Math.abs(f[3]) > 0.001f) {
                                    return; // 鏈夋枩鍒?閫忚锛屼笉鏄櫘閫?2D 缂╂斁锛岃烦杩?
                                }
                                float sx = f[0], sy = f[4];
                                if (sx <= 0f || sy <= 0f) {
                                    return;
                                }
                                if (Math.abs(sx - sy) <= 0.015f * Math.max(sx, sy)) {
                                    return; // 已经基本等比
                                }
                                float tw = src.width() * sx;
                                float th = src.height() * sy;
                                float s = Math.min(tw / src.width(), th / src.height());
                                float left = sx * src.left + f[2];
                                float top = sy * src.top + f[5];
                                float newTx = left + (tw - src.width() * s) / 2f - s * src.left;
                                float newTy = top + (th - src.height() * s) / 2f - s * src.top;
                                if (logged < 8) {
                                    logged++;
                                    log("systemui: wbfit src=" + src + " sx=" + sx + " sy=" + sy
                                            + " -> s=" + s + " t=(" + newTx + "," + newTy + ")");
                                }
                                f[0] = s;
                                f[1] = 0f;
                                f[2] = newTx;
                                f[3] = 0f;
                                f[4] = s;
                                f[5] = newTy;
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("=== systemui: workbench uniform-scale armed");
        } catch (Throwable t) {
            log("systemui: hook computePointMatrix failed: " + t);
        }
    }

    /**
     * 鍘熷瓙宸ヤ綔鍙伴椄闂細鍙妸 SystemUI 杩涚▼閲屽 ro.factory.authorized 鐨?*get(String,String)* 璇讳吉瑁呮垚 "0"銆?
     * 涓嶅奖鍝?launcher锛堝彟涓€涓繘绋嬶紝瀹冭 1 鎵嶈蛋 AOSP 杞満锛夛紝涔熶笉褰卞搷 SystemUI 閲?keyguard
     * SensorEventManager 鐨?getInt()锛堥偅鏉¤矾鐓ф棫璇诲埌 1锛夈€?
     */
    private void hookWorkbenchGate(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod("android.os.SystemProperties", cl,
                    "get", String.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if (param.args != null && param.args.length > 0
                                        && FACTORY_PROP.equals(param.args[0])) {
                                    param.setResult("0");
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("=== systemui: workbench gate armed (" + FACTORY_PROP + " -> 0)");
        } catch (Throwable t) {
            log("systemui: hook " + FACTORY_PROP + " fatal: " + t);
        }
        // 鍙屼繚闄╋細涓囦竴 ART 鎶婁笂闈㈢殑璋冪敤鍐呰仈浜嗭紝鐩存帴鍦?coordinator 鍒濆鍖栧悗鏀归潤鎬佸瓧娈点€?
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.wm.shell.vivomultitask.VivoMultiTaskController", cl,
                    "onInit", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            forceFactoryModeField(param);
                        }
                    });
        } catch (Throwable t) {
            log("systemui: hook VivoMultiTaskController.onInit failed: " + t);
        }
    }

    private void forceFactoryModeField(XC_MethodHook.MethodHookParam param) {
        try {
            ClassLoader cl = param.thisObject != null ? param.thisObject.getClass().getClassLoader()
                    : LauncherAnimProbe.class.getClassLoader();
            Class<?> coord = Class.forName("com.android.wm.shell.vivomultitask.VivoMultiTaskCoordinator",
                    false, cl);
            java.lang.reflect.Field f = coord.getDeclaredField("IN_EM_FACTORY_MODE");
            f.setAccessible(true);
            boolean before = f.getBoolean(null);
            XposedHelpers.setStaticBooleanField(coord, "IN_EM_FACTORY_MODE", false);
            boolean after = f.getBoolean(null);
            log("systemui: IN_EM_FACTORY_MODE " + before + " -> " + after);
        } catch (Throwable t) {
            log("systemui: force IN_EM_FACTORY_MODE failed: " + t);
        }
    }

    /**
     * Top drag handle popup (logs\114).
     *
     * Vivo's WMShell popup "Split ListPopMenu" (split / freeform / workbench, opened by
     * tapping or dragging the pill at the top of the screen) is marked with the vivo blur
     * material: VivoResourceAdapter.setMaterial(view, ctx, realtime_blur_state == 1)
     * -> View.setMaterial(258|208, 0) => transparent window + blur handled by SurfaceFlinger.
     *
     * On this ported ROM the SF blur extension never receives a region for that popup layer
     * (logcat: SurfaceControl: SetBlurRegion[0] ... blurLevel = 0), so the material paints
     * nothing at all and the menu is invisible (same class of bug as logs\112, different path).
     *
     * Fix: force the vendor's own non-blur branch (the one used when 高级材质 is off), i.e.
     * tint the popup background with vigour_listpopupwindow_background -> opaque menu.
     * cfg: popfix=0 turns the hook off (default 1).
     */
    private void hookPopMenuMaterial(ClassLoader cl) {
        if ("0".equals(cfg().get("popfix"))) {
            log("systemui: popfix=0, popup material hook skipped");
            return;
        }
        try {
            Class<?> adapter = XposedHelpers.findClass(
                    "com.vivo.smartmultiwindow.utils.VivoResourceAdapter", cl);
            XposedBridge.hookAllMethods(adapter, "setMaterial", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args != null && param.args.length == 3
                                && param.args[2] instanceof Boolean) {
                            param.args[2] = Boolean.FALSE;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("=== systemui: popup material -> opaque fallback (popfix on)");
        } catch (Throwable t) {
            log("systemui: hook VivoResourceAdapter.setMaterial failed: " + t);
        }
    }

    /**
     * Notification shade / control center background (logs\116).
     *
     * 高级材质 OFF (Settings.System.realtime_blur_state = 0): the shade draws a translucent base
     * plus a real blur of everything behind it -- verified on device 2026-11-11 20:15, looks
     * exactly like the pre-高级材质 reference.
     * 高级材质 ON (= 1): the panel switches to vivo's blur "material" = base alpha 0 plus HWUI
     * BackdropBlurDrawable, which never gets a background image on this ported ROM
     * (logcat: BackdropBlurDrawable::recalculateDrawParms: missing backgroundImage) =>
     * the panel is fully transparent.
     *
     * Fix: keep the setting at 1 for everyone else (the launcher reads it in its own process,
     * desktop widgets keep the 磨砂 look) but let the SystemUI process read 0, so the shade
     * keeps the branch that actually renders the blur.
     * cfg: shadeblur = 1 (default: force 0) | 0 (off) | log (only log who reads it)
     */
    private void hookShadeBlurSwitch(ClassLoader cl) {
        final String mode = cfg().get("shadeblur");
        if ("0".equals(mode)) {
            log("systemui: shadeblur=0, shade blur switch hook skipped");
            return;
        }
        final boolean force = !"log".equals(mode);
        final java.util.concurrent.atomic.AtomicInteger seen =
                new java.util.concurrent.atomic.AtomicInteger();
        try {
            Class<?> sys = XposedHelpers.findClass("android.provider.Settings$System", cl);
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        int idx = -1;
                        if (param.args != null) {
                            for (int i = 0; i < param.args.length; i++) {
                                if (param.args[i] instanceof String
                                        && "realtime_blur_state".equals(param.args[i])) {
                                    idx = i;
                                    break;
                                }
                            }
                        }
                        if (idx < 0) {
                            return;
                        }
                        if (seen.getAndIncrement() < 6) {
                            StringBuilder sb = new StringBuilder();
                            StackTraceElement[] st = new Throwable().getStackTrace();
                            for (int i = 1; i < st.length && i < 9; i++) {
                                sb.append("\n    ").append(st[i].getClassName())
                                        .append('.').append(st[i].getMethodName());
                            }
                            log("shadeblur: reader " + param.method.getName() + sb);
                        }
                        if (force) {
                            param.setResult(Integer.valueOf(0));
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            XposedBridge.hookAllMethods(sys, "getInt", h);
            XposedBridge.hookAllMethods(sys, "getIntForUser", h);
            log("=== systemui: shade blur switch armed, force0=" + force);
        } catch (Throwable t) {
            log("systemui: hook shade blur switch failed: " + t);
        }
    }

    /**
     * 蹇厖 30 绉掑叧鏈猴紙logs\87锛夈€?
     *
     * vivo 鐨?BatteryService 鎶?HealthInfo 鐨?maxChargingCurrentMicroamps /
     * maxChargingVoltageMicrovolts 褰撴垚 vivo 绉佹湁浣嶅煙鏉ヨВ鏋愶細
     *   temp1 = maxChargingCurrentMicroamps
     *     bit8=boardTemp, bit9=low_bat, bit20=last_mode, bit12..19=adapter_power ...
     *   temp2 = maxChargingVoltageMicrovolts
     *     bit0..15=soc_decimal, bit20..23=md_status ...
     * 鑱旀兂鐢垫睜 HAL 鎶ョ殑鏄湡瀹炵數娴?鐢靛帇锛堜緥濡?2.2A / 5V锛夛紝浜庢槸杩欎簺浣嶈璇锛?
     * ����� 5V2.2A �����������?adapter_power=25��soc_decimal=19264����� dumpsys ������€������?
     * 蹇厖鐢垫祦鏇村ぇ鏃?bit9/bit20 琚疆浣嶏紝BATTERY_CHANGED 灏卞甫涓?low_battery=1 /
     * last_mode_flag=1��SystemUI �?PowerWarningsManager ��������€������������€�����?
     * 灏嗗湪 30 绉掑悗鍏虫満銆嶏紝鍊掕鏃剁粨鏉熻皟鐢?StatusBarService.shutdown() 鐪熺殑鍏虫満銆?
     *
     * �����SystemUI ������€��������������� BATTERY_CHANGED ������������������������������
     * 鎶婅繖涓や釜浼爣蹇楁竻鎴?0锛岃 PowerUI 璧版甯稿垎鏀紱鐪熶綆鐢碉紙<=5%锛変繚鎸佸師鏍枫€?
     */
    private void hookLowBatteryCountdown(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.systemui.power.PowerUI$Receiver", cl, "onReceive",
                    android.content.Context.class, Intent.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                Intent it = (Intent) param.args[1];
                                if (it == null
                                        || !"android.intent.action.BATTERY_CHANGED".equals(it.getAction())) {
                                    return;
                                }
                                int level = it.getIntExtra("level", 100);
                                int lowBat = it.getIntExtra("low_battery", 0);
                                int lastMode = it.getIntExtra("last_mode_flag", 0);
                                if ((lowBat != 0 || lastMode != 0) && level > 5) {
                                    it.putExtra("low_battery", 0);
                                    it.putExtra("last_mode_flag", 0);
                                    log("systemui: drop bogus low_battery=" + lowBat
                                            + " last_mode=" + lastMode + " at level=" + level
                                            + " plug=" + it.getIntExtra("plugged", 0));
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("=== systemui: low-battery countdown guard armed");
        } catch (Throwable t) {
            log("systemui: low-battery countdown guard failed: " + t);
        }
    }

    private void hookGestures(ClassLoader cl) {
        // (1) 绔栨粦 CURRENT_APP -> RECENTS
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.quickstep.gesture.otheractivity.VivoOtherActivityInputConsumer", cl,
                    "calculateGestureEndTarget", boolean.class, float.class, float.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                lastConsumer = p.thisObject;
                                Object res = p.getResult();
                                log("OAIC calc cancel=" + p.args[0] + " velY=" + p.args[2]
                                        + " -> " + res);
                                if (res != null && "CURRENT_APP".equals(res.toString())
                                        && !Boolean.TRUE.equals(p.args[0])) {
                                    float vx = ((Number) p.args[1]).floatValue();
                                    float vy = ((Number) p.args[2]).floatValue();
                                    if (Math.abs(vy) >= Math.abs(vx)) {
                                        Object recents = XposedHelpers.getStaticObjectField(
                                                res.getClass(), "RECENTS");
                                        p.setResult(recents);
                                        log("  -> override CURRENT_APP to RECENTS");
                                    }
                                }
                                // A 鏂规闅旂瀹為獙锛氭妸 HOME 涔熷垽鎴?RECENTS銆?
                                // 鐩殑锛氬鏋滆繖鏍疯澶囨案涓嶅啀鍧忥紝灏辫瘉鏄?姣掑湪 HOME 鏀跺熬"杩欐潯璺€?
                                if (res != null && "HOME".equals(res.toString())
                                        && "1".equals(cfg().get("allrecents"))
                                        && !Boolean.TRUE.equals(p.args[0])) {
                                    Object recents = XposedHelpers.getStaticObjectField(
                                            res.getClass(), "RECENTS");
                                    p.setResult(recents);
                                    log("  -> [allrecents] override HOME to RECENTS");
                                }
                            } catch (Throwable t) {
                                log("OAIC err " + t);
                            }
                        }
                    });
            log("hooked OAIC.calculateGestureEndTarget");
        } catch (Throwable t) {
            log("hook OAIC FAILED: " + t);
        }

        // (2) 璁板綍鐩爣 + RECENTS 鏃朵笉鏀舵垚 home
        try {
            Class<?> gp = XposedHelpers.findClass(
                    "com.android.quickstep.gesture.otheractivity.VivoOtherActivityGestureProcessor", cl);
            XposedBridge.hookAllMethods(gp, "onGestureEnded", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        StringBuilder sb = new StringBuilder("onGestureEnded");
                        if (p.args != null) {
                            for (int i = 0; i < p.args.length; i++) {
                                sb.append(" a").append(i).append('=').append(p.args[i]);
                            }
                        }
                        log(sb.toString());
                        try {
                            Object w = XposedHelpers.getObjectField(p.thisObject, "mRecentsAnimationWrapper");
                            Object ic = XposedHelpers.getObjectField(p.thisObject, "mInputConsumerController");
                            log("  wrapper=" + (w == null ? "NULL(浼氳蛋鏃犲姩鐢荤殑鎻愬墠閫€鍑哄垎鏀?" : "ok")
                                    + " inputConsumerCtl=" + (ic == null ? "NULL" : "ok"));
                        } catch (Throwable t) {
                            log("  peek err " + t);
                        }
                        try {
                            // ����������isEmpty=true �?handleNormalGestureEnd ����� RECENTS �����������?HOME
                            Object plugin = XposedHelpers.getObjectField(p.thisObject, "mRecentsPlugin");
                            if (plugin == null) {
                                log("  plugin=NULL (閫€鍖栨垚 HOME 鐨勫珜鐤?");
                            } else {
                                log("  plugin=" + plugin.getClass().getName()
                                        + " overviewEmpty=" + XposedHelpers.callMethod(plugin, "isIOverviewInterfaceEmpty"));
                            }
                        } catch (Throwable t) {
                            log("  plugin peek err " + t);
                        }
                        if (p.args != null && p.args.length > 0) {
                            lastEndTarget = String.valueOf(p.args[0]);
                        }
                        lastGp = p.thisObject;
                        lastEndMs = android.os.SystemClock.uptimeMillis();
                        try {
                            Object pkg = XposedHelpers.callMethod(p.thisObject, "getHandledTaskPackageName");
                            if (pkg != null) {
                                lastPkg = String.valueOf(pkg);
                            }
                        } catch (Throwable ignored) {
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("hooked onGestureEnded");

            // �?��������HOME ��������������� vivo ���������������� AOSP ���������������
            //   mAppToHome*AnimEnd 杩欎簺鏍囧織姘歌繙涓嶄細缃綅锛?
            //   finishAppToHomeIfNeeded(false) 灏变細涓€鐩存棭閫€ 鈫?finishRecentsAnimation 姘镐笉鎵ц
            //   鈫?shell 渚?recents 鍔ㄧ敾姘镐笉缁撴潫 鈫?WMS 杈撳叆娑堣垂鑰呬竴鐩村紑鐫€ 鈫?涔嬪悗鎵嬪娍鍏ㄦ銆?
            //   杩欓噷鍦ㄨ秴鏃跺悗寮哄埗鎵ц finishAppToHomeIfNeeded(true)锛堢粫杩囨爣蹇楃殑寮哄埗鏀跺熬锛夈€?
            XposedBridge.hookAllMethods(gp, "onGestureEnded", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length == 0) {
                            return;
                        }
                        if (!"HOME".equals(String.valueOf(p.args[0]))) {
                            return;
                        }
                        String fixMode = cfg().get("fix");
                        if (!"home".equals(fixMode) && !"all".equals(fixMode)) {
                            return;
                        }
                        final Object gpObj = p.thisObject;
                        int delay = fixDelay();
                        main().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Object st = XposedHelpers.getObjectField(gpObj, "mCurrentState");
                                    boolean recovered = XposedHelpers.getBooleanField(
                                            gpObj, "mHasRecoverLauncherUIToHome");
                                    log("FIX force finishAppToHomeIfNeeded(true): state=" + st
                                            + " recoveredToHome=" + recovered);
                                    log("  flags: rect=" + boolOr(gpObj, "mAppToHomeRectAnimEnd")
                                            + " wallpaper=" + boolOr(gpObj, "mAppToHomeWallpaperAnimEnd")
                                            + " scale=" + boolOr(gpObj, "mAppToHomeLauncherScaleAnimEnd")
                                            + " alpha=" + boolOr(gpObj, "mAppToHomeLauncherAlphaAnimEnd")
                                            + " statusBar=" + boolOr(gpObj, "mAppToHomeStatusBarAlphaAnimEnd")
                                            + " gestureBar=" + boolOr(gpObj, "mAppToHomeGestureBarAlphaAnimEnd")
                                            + " blur=" + boolOr(gpObj, "mAppToHomeBlurAnimEnd"));
                                    if (String.valueOf(st).contains("TO_HOME_ANIMATING") && !recovered) {
                                        XposedHelpers.callMethod(gpObj, "finishAppToHomeIfNeeded",
                                                Boolean.TRUE);
                                        log("FIX force-finish invoked");
                                    } else {
                                        log("FIX skip (state already moved on)");
                                    }
                                } catch (Throwable t) {
                                    log("FIX force-finish err " + t);
                                }
                            }
                        }, delay);
                    } catch (Throwable t) {
                        log("FIX schedule err " + t);
                    }
                }
            });
            log("hooked onGestureEnded post-finish fix");

            XposedBridge.hookAllMethods(gp, "finishRecentsAnimation", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    // recentsfix=1: old "RECENTS stays" workaround that forces toHome -> false.
                    // It also keeps the recents view from settling, so it is OFF by default now
                    // (logs\96: with it on, the recents UI bounces back to the app and the
                    //  "swipe up to end app" gesture never removes anything).
                    if (!"1".equals(cfg().get("recentsfix"))) {
                        return;
                    }
                    if (!"RECENTS".equals(lastEndTarget) || p.args == null) {
                        return;
                    }
                    for (int i = 0; i < p.args.length; i++) {
                        if (Boolean.TRUE.equals(p.args[i])) {
                            p.args[i] = Boolean.FALSE;
                            log("finishRecentsAnimation arg" + i + " toHome -> false (RECENTS)");
                            break;
                        }
                    }
                }
            });
            log("hooked finishRecentsAnimation (RECENTS stays)");
        } catch (Throwable t) {
            log("hook GP FAILED: " + t);
        }

        // (4) �?hook��mRecentsAnimationStarted �����
        try {
            Class<?> vrc = XposedHelpers.findClass(
                    "com.android.wm.shell.compat.VivoRecentsAnimationControllerCompat", cl);
            XposedBridge.hookAllMethods(vrc, "finish", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object c = lastConsumer;
                        if (c != null) {
                            boolean before = XposedHelpers.getBooleanField(c, "mRecentsAnimationStarted");
                            XposedHelpers.setBooleanField(c, "mRecentsAnimationStarted", false);
                            if (diag()) {
                                log("post-finish: mRecentsAnimationStarted " + before + " -> false");
                            }
                        }
                    } catch (Throwable t) {
                        log("post-finish reset err " + t);
                    }
                    // 娉ㄦ剰锛氳繖閲屾浘缁忚瘯杩囪ˉ finishWithMode / setInputConsumerEnabled(false)锛屽潎鏃犳晥銆?
                    // 鐪熸鐨勬敹灏惧湪 finishAppToHomeIfNeeded(true)锛岃涓婇潰 onGestureEnded 鐨勪慨澶?hook銆?
                }
            });
            log("hooked VRC.finish (clear mRecentsAnimationStarted)");
        } catch (Throwable t) {
            log("hook VRC.finish FAILED: " + t);
        }

        // (5) 瑙傛祴 SwipeAnimationTargetSet 寮€鍏?+ 淇
        try {
            Class<?> sat = XposedHelpers.findClass(
                    "com.android.quickstep.utils.SwipeAnimationTargetSet", cl);
            XposedBridge.hookAllMethods(sat, "enableInputConsumer", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        lastTargetSet = p.thisObject;
                        long sinceEnd = android.os.SystemClock.uptimeMillis() - lastEndMs;
                        if (diag()) {
                            log("SAT.enableInputConsumer target=" + lastEndTarget
                                    + " sinceEnd=" + sinceEnd + "ms");
                        }
                        // 鍙湁 fix=all 鎵嶅湪"鎵嬪娍缁撴潫鍚庤 enable"杩欎釜鐐瑰叧闂紱
                        // 榛樿(fix=home)鍙潬 VRC.finish 鍏筹紝閬垮厤鎵撴柇鍔ㄧ敾銆?
                        String fixMode = cfg().get("fix");
                        boolean want = "all".equals(fixMode)
                                && sinceEnd >= 0 && sinceEnd < 500;
                        if (want) {
                            Object ctl = XposedHelpers.getObjectField(p.thisObject, "controller");
                            if (ctl != null) {
                                scheduleDisable(ctl, fixDelay(), "post-end-enable");
                            }
                        }
                    } catch (Throwable t) {
                        log("SAT.enableInputConsumer err " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(sat, "disableInputConsumer", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (diag()) {
                        log("SAT.disableInputConsumer target=" + lastEndTarget + "\n" + callers(5));
                    }
                }
            });
            XposedBridge.hookAllMethods(sat, "finishController", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        lastTargetSet = p.thisObject;
                        Object ctl = XposedHelpers.getObjectField(p.thisObject, "controller");
                        String tgt = lastEndTarget;
                        Object toHome = (p.args != null && p.args.length > 0) ? p.args[0] : "?";
                        Object mode = (p.args != null && p.args.length > 3) ? p.args[3] : "?";
                        log("SAT.finishController toHome=" + toHome + " mode=" + mode
                                + " target=" + tgt);
                        String fixMode = cfg().get("fix");
                        boolean want = "all".equals(fixMode)
                                || ("home".equals(fixMode) && "HOME".equals(tgt));
                        if (want && ctl != null) {
                            scheduleDisable(ctl, fixDelay(), "fix");
                        }
                    } catch (Throwable t) {
                        log("SAT.finishController err " + t);
                    }
                }
            });
            log("hooked SAT enable/disable/finishController");
        } catch (Throwable t) {
            log("hook SAT FAILED: " + t);
        }

        // (5b) 瑙傛祴琚?recents 娑堣垂鑰呮帴璧扮殑瑙︽懜
        try {
            Class<?> raw = XposedHelpers.findClass(
                    "com.android.quickstep.RecentsAnimationWrapper", cl);
            XposedBridge.hookAllMethods(raw, "onInputConsumerEvent", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (diag()) {
                        Object ev = p.args[0];
                        String extra = "";
                        if (ev instanceof MotionEvent) {
                            MotionEvent me = (MotionEvent) ev;
                            extra = " action=" + me.getAction() + " xy=" + me.getX() + "," + me.getY();
                        }
                        log("RAW.onInputConsumerEvent " + ev + extra);
                    }
                }
            });
            log("hooked RecentsAnimationWrapper.onInputConsumerEvent");
        } catch (Throwable t) {
            log("hook RAW FAILED: " + t);
        }

        // (5c) 瑙傛祴 q.a 鏈湴 handler 浣曟椂琚疆绌?
        try {
            XposedHelpers.findAndHookMethod("q.a", cl, "g", "q.a$b", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (diag()) {
                        log("q.a.g handler=" + (p.args[0] == null ? "null" : "set"));
                    }
                }
            });
            log("hooked q.a.g");
        } catch (Throwable t) {
            log("hook q.a.g FAILED: " + t);
        }

        // (5d) 瑙傛祴 d3.m = IRecentsAnimationController.setInputConsumerEnabled 璋冪敤鐐?
        try {
            XposedHelpers.findAndHookMethod("apptransition.d3", cl, "m",
                    boolean.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            if (diag()) {
                                log("d3.m setInputConsumerEnabled=" + p.args[0]
                                        + " caller=" + p.args[1]);
                            }
                        }
                    });
            log("hooked d3.m");
        } catch (Throwable t) {
            log("hook d3.m FAILED: " + t);
        }
        // (6) 瑙傛祴 UpSlide -> launcher 鐨?AIDL 鍥炶皟锛堟墜鍔垮埌搴曟湁娌℃湁閫佽繘鏉ワ級
        try {
            Class<?> cb = XposedHelpers.findClass("cd.g$a", cl);
            XposedBridge.hookAllMethods(cb, "A3", new XC_MethodHook() {
                private long lastLog;

                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastLog > 1000L) {
                        lastLog = now;
                        log("UP.A3 (move) x=" + p.args[0] + " y=" + p.args[1]);
                    }
                }
            });
            XposedBridge.hookAllMethods(cb, "O0", new XC_MethodHook() {
                private long lastLog;

                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastLog > 1000L) {
                        lastLog = now;
                        log("UP.O0 (move)");
                    }
                }
            });
            log("hooked UP move callbacks (A3/O0)");

            // ��������������������������������������€�������
            String[] rest = {"B3", "H", "H2", "N2", "W2", "X0", "a1", "i1", "j3",
                    "l0", "n3", "p", "r1", "scaleLauncher", "t2", "w", "y3"};
            for (String m : rest) {
                try {
                    final String name = m;
                    XposedBridge.hookAllMethods(cb, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                StringBuilder sb = new StringBuilder("UP.").append(name).append('(');
                                if (p.args != null) {
                                    for (int i = 0; i < p.args.length; i++) {
                                        if (i > 0) {
                                            sb.append(',');
                                        }
                                        sb.append(p.args[i]);
                                    }
                                }
                                sb.append(')');
                                log(sb.toString());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            // UpSlide �?launcher ��������������������������"�?��UpSlide ������������������
            String[] ask = {"c3", "l2", "r"};
            for (String m : ask) {
                try {
                    final String name = m;
                    XposedBridge.hookAllMethods(cb, m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            log("UP.ask " + name + "() -> " + p.getResult());
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            log("hooked UP state callbacks");
        } catch (Throwable t) {
            log("hook UP FAILED: " + t);
        }

        // (7) 瑙傛祴鎵嬪娍绠＄嚎鍏ュ彛
        try {
            Class<?> gp = XposedHelpers.findClass(
                    "com.android.quickstep.gesture.otheractivity.VivoOtherActivityGestureProcessor", cl);
            XposedBridge.hookAllMethods(gp, "onGestureStarted", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("GP.onGestureStarted args=" + (p.args == null ? 0 : p.args.length));
                }
            });
            XposedBridge.hookAllMethods(gp, "onMotionDown", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("GP.onMotionDown isGesture=" + (p.args != null && p.args.length > 0 ? p.args[0] : "?"));
                }
            });
            log("hooked GP onGestureStarted/onMotionDown");

            // ���€�����������������������?�������������€?������?
            XposedBridge.hookAllMethods(gp, "updateCurrentGestureState", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object old = XposedHelpers.getObjectField(p.thisObject, "mCurrentState");
                        log("STATE " + old + " -> " + (p.args != null && p.args.length > 0 ? p.args[0] : "?"));
                    } catch (Throwable t) {
                        log("STATE err " + t);
                    }
                }
            });
            log("hooked updateCurrentGestureState");

            XposedBridge.hookAllMethods(gp, "resetRecentsAnimationState", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("resetRecentsAnimationState() called");
                }
            });
        } catch (Throwable t) {
            log("hook GP entry FAILED: " + t);
        }

        // (8) 瑙傛祴 TouchInteractionService 鐨勬墜鍔胯緭鍏ョ洃瑙嗗櫒锛堢湡姝ｇ殑瑙︽懜鏉ユ簮锛?
        try {
            Class<?> tis = XposedHelpers.findClass("com.android.quickstep.TouchInteractionService", cl);
            XposedBridge.hookAllMethods(tis, "initInputMonitor", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("TIS.initInputMonitor >>> before");
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object compat = XposedHelpers.getObjectField(p.thisObject, "mInputMonitorCompat");
                        Object recv = XposedHelpers.getObjectField(p.thisObject, "mInputEventReceiver");
                        Object tries = XposedHelpers.getObjectField(p.thisObject, "mTryInitTimes");
                        log("TIS.initInputMonitor <<< monitor=" + (compat == null ? "NULL" : "ok")
                                + " receiver=" + (recv == null ? "NULL" : "ok")
                                + " tries=" + tries);
                    } catch (Throwable t) {
                        log("TIS.initInputMonitor peek err " + t);
                    }
                }
            });
            XposedBridge.hookAllMethods(tis, "disposeEventHandlers", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("TIS.disposeEventHandlers");
                }
            });
            XposedBridge.hookAllMethods(tis, "useInputMonitor", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    log("TIS.useInputMonitor -> " + p.getResult());
                }
            });
            log("hooked TIS input monitor");
        } catch (Throwable t) {
            log("hook TIS FAILED: " + t);
        }

        // (9) 绗?姝ユ帰閽堬細鍥炴闈㈠姩鐢婚摼鍒板簳鏂湪鍝竴鐜?
        try {
            Class<?> sfh = XposedHelpers.findClass("com.android.quickstep.VivoSfAnimaHelper", cl);
            XposedBridge.hookAllMethods(sfh, "startRecentAnim", new XC_MethodHook() {

                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        lastSfHelper = p.thisObject;
                        Object canStart = XposedHelpers.callMethod(p.thisObject, "isCanStartSFAnima");
                        log("SF.startRecentAnim >>> canStartSFAnima=" + canStart
                                + " dir=" + objOr(p.args[0], "f1580e")
                                + " sfFlag=" + objOr(p.args[0], "f1578c"));
                    } catch (Throwable t) {
                        log("SF.startRecentAnim before err " + t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object r = p.getResult();
                        Object n = objOr(p.thisObject, "mSfAppToHomeStart");
                        log("SF.startRecentAnim <<< result=" + (r == null ? "NULL(鍔ㄧ敾娌″缓鍑烘潵)" : "ok")
                                + " mSfAppToHomeStart=" + n);
                    } catch (Throwable t) {
                        log("SF.startRecentAnim after err " + t);
                    }
                }
            });
            log("hooked VivoSfAnimaHelper.startRecentAnim");

            // nosf=1锛氳 isCanStartSFAnima() 鎭掍负 false
            // 鈫?uVar.f1578c=false 鈫?r5.f1481i=false 鈫?璧版湰鍦?spring 鍔ㄧ敾锛岃€屼笉鏄娲剧粰缂哄け鐨?SF 鏈嶅姟
            XposedBridge.hookAllMethods(sfh, "isCanStartSFAnima", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if ("1".equals(cfg().get("nosf"))) {
                        p.setResult(Boolean.FALSE);
                        log("SF.isCanStartSFAnima -> forced false (nosf)");
                    }
                }
            });
            log("hooked isCanStartSFAnima (nosf switch)");

            // 鍚屾鎶?isSfSwitchOpen() 涔熺疆 false锛?
            // 鍚﹀垯鍔ㄧ敾璧版湰鍦般€佽€?onAnimationEnd 浠嶆寜 SF 鍒嗘敮鏀跺熬 鈫?鍥炬爣鍙樺舰 / 璇ュ簲鐢ㄧ偣涓嶅紑銆?
            try {
                Class<?> sfImpl = XposedHelpers.findClass(
                        "com.android.quickstep.VivoSfAnimaHelper$1", cl);
                XposedBridge.hookAllMethods(sfImpl, "isSfSwitchOpen", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        if ("1".equals(cfg().get("nosf"))) {
                            p.setResult(Boolean.FALSE);
                        }
                    }
                });
                log("hooked isSfSwitchOpen (nosf switch)");
            } catch (Throwable t) {
                log("hook isSfSwitchOpen FAILED: " + t);
            }
        } catch (Throwable t) {
            log("hook SFH FAILED: " + t);
        }

        try {
            Class<?> vac = XposedHelpers.findClass(
                    "com.android.quickstep.gesture.otheractivity.VivoGestureAnimationController", cl);
            XposedBridge.hookAllMethods(vac, "startAppToHomeAnim", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object anim = null;
                        try {
                            anim = XposedHelpers.getObjectField(p.thisObject, "mAppToHomeWindowIconAnim");
                        } catch (Throwable ignored) {
                        }
                        log("VAC.startAppToHomeAnim <<< iconAnim="
                                + (anim == null ? "NULL" : "ok"));
                        if (anim != null) {
                            lastR5 = anim;
                            // B ������������������������������������ r5��WindowAndIconAnim���€?
                            // 娉ㄦ剰锛氬繀椤讳紶**瀵硅薄鏈韩**锛屼笉鑳界敤瀛楃涓插寲鐨?objOr()銆?
                            applyIconFix(anim);
                            // 鍔ㄧ敾缁撴潫鏃惰ˉ涓€娆″浘鏍囨敹灏撅紙nosf 涓?onAnimationEnd 鐨勬敹鍥炬爣鍒嗘敮琚烦杩囷紝
                            // ���������������������������������������?
                            if (String.valueOf(cfg().get("iconfix")).contains("end")) {
                                main().postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        finishIconAtEnd("t+1200");
                                    }
                                }, 1200L);
                                main().postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        finishIconAtEnd("t+2200");
                                    }
                                }, 2200L);
                            }
                        }
                    } catch (Throwable t) {
                        log("VAC.startAppToHomeAnim err " + t);
                    }
                }
            });
            log("hooked VivoGestureAnimationController.startAppToHomeAnim");
        } catch (Throwable t) {
            log("hook VAC FAILED: " + t);
        }

        try {
            Class<?> gp2 = XposedHelpers.findClass(
                    "com.android.quickstep.gesture.otheractivity.VivoOtherActivityGestureProcessor", cl);
            XposedBridge.hookAllMethods(gp2, "onSfAppToHomeAnimStart", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("GP.onSfAppToHomeAnimStart");
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.args != null && p.args.length > 0) {
                        applyIconFix(p.args[0]);
                    }
                }
            });
            XposedBridge.hookAllMethods(gp2, "onSfAppToHomeAnimEnd", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("GP.onSfAppToHomeAnimEnd");
                }
            });
            log("hooked GP onSfAppToHomeAnimStart/End");
        } catch (Throwable t) {
            log("hook GP sf anim FAILED: " + t);
        }
    }

    /**
     * B ������������������������������������������������������������€?
     * ����������������?�����/�����"���������������������������������€��€?
     * mode: 0=鍏? finish=璁╁浘鏍囩珛鍒昏惤浣? hide=闅愯棌娴姩鍥炬爣灞? finish,hide=閮藉仛
     */
    private static void applyIconFix(Object r5) {
        // 鏈轰富 2026-11-07 鍙戠幇鐨勮Е鍙戞潯浠讹細鍥炴闈㈠姩鐢昏繕娌＄粨鏉熷氨鐐瑰浘鏍囷紝浼氬悶鎺夌偣鍑诲苟鎶?launcher 鎼炶繘鍧忕姸鎬併€?
        // 鍔ㄧ敾寮€濮嬪悗 1.5s 鍐呭彧鍏佽鐐光€滄鍦ㄥ洖妗岄潰鐨勯偅涓簲鐢ㄢ€濈殑鍥炬爣锛堟墦鏂姩鐢荤洿鎺ュ紑锛夛紱
        // 鐐瑰埆鐨勫浘鏍囦竴寰嬪悶鎺夛紝閬垮厤璇惎鍔?lastPkg銆?
        clickBlockUntil = android.os.SystemClock.uptimeMillis() + 1500L;
        // homecut=N锛氬洖妗岄潰鍔ㄧ敾寮€濮?N ms 鍚庡己鍒舵敹灏撅紙鐢ㄤ簬閬垮紑鍔ㄧ敾鏈熬鍥炬爣鎷変几锛夈€?
        // 0=鍏筹紙榛樿锛夈€傛瘡鍙版満鍣?鏂瑰悜鐨勬渶浣虫椂闂翠笉鍚岋紝cfg 閲岃皟锛屾敼瀹屼笉闇€瑕侀噸瑁呫€?
        try {
            final int cutMs = Integer.parseInt(cfg().get("homecut"));
            if (cutMs > 0) {
                final int token = ++homeCutToken;
                final Object gp0 = lastGp;
                main().postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (token != homeCutToken) {
                            return;
                        }
                        log("homecut: force finish at " + cutMs + "ms");
                        try {
                            // 鍏堣鏈湴 spring 鍔ㄧ敾鐩存帴璧版敹灏撅紙b()锛夛紝鍚﹀垯 finishAppToHome 鍙敹 recents锛?
                            // ��������������������������������������������?������?
                            Object r5 = lastR5;
                            if (r5 != null) {
                                XposedHelpers.callMethod(r5, "b");
                                log("homecut: r5.b() ok");
                            }
                        } catch (Throwable t) {
                            log("homecut r5.b err " + t);
                        }
                        try {
                            if (gp0 != null) {
                                XposedHelpers.callMethod(gp0, "finishAppToHomeIfNeeded", Boolean.TRUE);
                            } else {
                                log("homecut: lastGp null");
                            }
                        } catch (Throwable t) {
                            log("homecut finish err " + t);
                        }
                        finishIconAtEnd("homecut");
                    }
                }, cutMs);
            }
        } catch (Throwable ignored) {
        }
        try {
            Object ih = null;
            for (String fn : new String[]{"f", "mIconHelper", "f1478f"}) {
                try {
                    ih = XposedHelpers.getObjectField(r5, fn);
                    if (ih != null) {
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (ih != null) {
                lastIconHelper = ih;
                try {
                    lastIconPkg = String.valueOf(XposedHelpers.callMethod(ih, "getPackageName"));
                    log("anim icon pkg=" + lastIconPkg);
                } catch (Throwable t) {
                    log("anim icon pkg err " + t);
                }
            }
        } catch (Throwable t) {
            log("anim icon get err " + t);
        }
        try {
            dumpR5Once(r5);
            String mode = cfg().get("iconfix");
            if (mode == null || "0".equals(mode) || r5 == null) {
                return;
            }
            log("iconfix: mode=" + mode + " r5=" + r5);
            if (mode.contains("hide") && lastSfHelper != null) {
                try {
                    XposedHelpers.callMethod(lastSfHelper, "hideFloatingIconView", r5, lastPkg);
                    log("iconfix: hideFloatingIconView called");
                } catch (Throwable t) {
                    log("iconfix hide err " + t);
                }
            }
            if (mode.contains("finish")) {
                Object iconHelper = null;
                // 瑁呮満鐗堝瓧娈垫槸鍗曞瓧姣嶆贩娣嗭細a,b,c,d,e,f... 鍏朵腑 f = 鍥炬爣 helper锛堝搴斿弽缂栬瘧婧?f1478f锛?
                for (String fn : new String[]{"f", "mIconHelper", "f1478f"}) {
                    try {
                        iconHelper = XposedHelpers.getObjectField(r5, fn);
                        if (iconHelper != null) {
                            log("iconfix: iconHelper via field '" + fn + "' -> "
                                    + iconHelper.getClass().getName());
                            break;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (iconHelper != null) {
                    dumpOnce(iconHelper.getClass(), "ICONHELPER");
                    // B' ���€���������������€�€�����������?�?�����"��������������������������€?
                    // 鍙湪 cfg 閲屽啓澶氫釜锛堥€楀彿鍒嗛殧锛夛細q0 / x / f / o / p / g
                    if (mode.contains("q0")) {
                        try {
                            XposedHelpers.callMethod(iconHelper, "Q", Boolean.FALSE);
                            log("iconfix: iconHelper.Q(false) ok");
                        } catch (Throwable t) {
                            log("iconfix: Q err " + t);
                        }
                    }
                    if (mode.contains("x")) {
                        try {
                            XposedHelpers.callMethod(iconHelper, "x");
                            log("iconfix: iconHelper.x() ok");
                        } catch (Throwable t) {
                            log("iconfix: x err " + t);
                        }
                    }
                    if (mode.contains("fo")) {
                        try {
                            XposedHelpers.callMethod(iconHelper, "F");
                            log("iconfix: iconHelper.F() ok");
                        } catch (Throwable t) {
                            log("iconfix: F err " + t);
                        }
                    }
                    if (mode.contains("pp")) {
                        try {
                            XposedHelpers.callMethod(iconHelper, "p", Boolean.FALSE, "probe");
                            log("iconfix: iconHelper.p(false) ok");
                        } catch (Throwable t) {
                            log("iconfix: p err " + t);
                        }
                    }
                    if (mode.contains("gg")) {
                        try {
                            XposedHelpers.callMethod(iconHelper, "g",
                                    Boolean.FALSE, Boolean.TRUE, "probeIconFix");
                            log("iconfix: iconHelper.g(false,true) ok");
                        } catch (Throwable t) {
                            log("iconfix: g err " + t);
                        }
                    }
                } else {
                    log("iconfix: iconHelper NULL");
                }
            }
        } catch (Throwable t) {
            log("iconfix err " + t);
        }
    }

    private static volatile Object lastR5;
    /** 鍥炴闈㈠姩鐢绘湡闂村睆钄界偣鍑伙紝闃叉鐐瑰湪娴眰涓婃妸 launcher 鐘舵€佹悶鍧忥紙2026-11-07 鏈轰富鍙戠幇锛?*/
    private static volatile long clickBlockUntil;
    /** 鏈€杩戜竴娆℃墜鍔跨殑 GestureProcessor锛堢敤鏉ユ墦鏂洖妗岄潰鍔ㄧ敾锛?*/
    private static volatile Object lastGp;
    /** 鍥炴闈㈠姩鐢讳腑鈥滄鍦ㄥ洖妗岄潰鐨勯偅涓簲鐢ㄢ€濈殑鍥炬爣 helper / 鍖呭悕锛?026-11-07锛?*/
    private static volatile Object lastIconHelper;
    private static volatile String lastIconPkg;
    /** homecut 鐨勫簭鍙凤紝闃叉鏃у姩鐢荤殑寤惰繜浠诲姟璇垏鏂板姩鐢?*/
    private static volatile int homeCutToken;

    private void hookClickGuard(ClassLoader cl) {
        try {
            Class<?> view = XposedHelpers.findClass("android.view.View", cl);
            XposedBridge.hookAllMethods(view, "performClick", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    long until = clickBlockUntil;
                    if (until > 0 && android.os.SystemClock.uptimeMillis() < until) {
                        p.setResult(Boolean.FALSE);
                        log("clickguard: drop performClick during home anim");
                    }
                }
            });
            log("hooked View.performClick (click guard)");
            // 鍙涪 performClick 杩樹笉澶燂細娴眰 View 鐨?touch 搴忓垪鏈韩浼氭妸 launcher 鐘舵€佹悶鍧忋€?
            // 鐩存帴鍦?Activity.dispatchTouchEvent 灞傛妸鍥炴闈㈠姩鐢绘湡闂达紙1.5s锛夌殑瑙︽懜鍚炴帀銆?
            try {
                Class<?> act = XposedHelpers.findClass("android.app.Activity", cl);
                XposedBridge.hookAllMethods(act, "dispatchTouchEvent", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        long until = clickBlockUntil;
                        if (until > 0 && android.os.SystemClock.uptimeMillis() < until) {
                            // 鏈轰富 2026-11-07锛氱偣浠讳綍搴旂敤閮芥墦鏂姩鐢诲苟鎵撳紑瀵瑰簲搴旂敤銆?
                            // 鍦?ACTION_DOWN 灏卞己鍒舵敹灏撅紙姝ゆ椂鐘舵€佽繕鏄?TO_HOME_ANIMATING锛岃兘鏀讹級锛?
                            // 鐒跺悗**涓嶅悶瑙︽懜**锛岃杩欐 DOWN/UP 鐩存帴钀藉埌妗岄潰鍥炬爣涓婏紝鐢?launcher 姝ｅ父鍚姩銆?
                            Object ev0 = p.args != null && p.args.length > 0 ? p.args[0] : null;
                            if (ev0 instanceof MotionEvent
                                    && ((MotionEvent) ev0).getActionMasked() == MotionEvent.ACTION_DOWN) {
                                Object gp = lastGp;
                                if (gp != null) {
                                    try {
                                        XposedHelpers.callMethod(gp, "finishAppToHomeIfNeeded", Boolean.TRUE);
                                        log("clickguard: interrupt anim at DOWN (pass touch to icon)");
                                    } catch (Throwable t) {
                                        log("clickguard: interrupt at DOWN err " + t);
                                    }
                                }
                                clickBlockUntil = 0;
                                return; // 涓?setResult锛氳瑙︽懜缁х画娲惧彂缁欐闈㈠浘鏍?
                            }
                        }
                        if (until > 0 && android.os.SystemClock.uptimeMillis() < until) {
                            try {
                                Object evObj = p.args != null && p.args.length > 0 ? p.args[0] : null;
                                if (evObj instanceof MotionEvent
                                        && ((MotionEvent) evObj).getActionMasked() == MotionEvent.ACTION_UP) {
                                    MotionEvent me = (MotionEvent) evObj;
                                    final float tx = me.getX();
                                    final float ty = me.getY();
                                    Object ih = lastIconHelper;
                                    boolean inside = false;
                                    if (ih != null) {
                                        for (String mn : new String[]{"J", "E"}) {
                                            try {
                                                Object rr = XposedHelpers.callMethod(ih, mn);
                                                if (rr instanceof android.graphics.RectF) {
                                                    android.graphics.RectF r = (android.graphics.RectF) rr;
                                                    boolean hit = r.width() > 0 && r.height() > 0
                                                            && tx >= r.left - 80 && tx <= r.right + 80
                                                            && ty >= r.top - 80 && ty <= r.bottom + 80;
                                                    log("clickguard: icon " + mn + "=" + r
                                                            + " touch=" + tx + "," + ty + " -> " + (hit ? "inside" : "outside"));
                                                    if (hit) {
                                                        inside = true;
                                                        break;
                                                    }
                                                }
                                            } catch (Throwable ignored) {
                                            }
                                        }
                                    }
                                    String pkg = null;
                                    if (inside) {
                                        pkg = (lastIconPkg != null && !lastIconPkg.isEmpty() ? lastIconPkg : lastPkg);
                                    } else if (p.thisObject instanceof Activity) {
                                        // 鐐圭殑鏄埆鐨勫浘鏍囷細鎵捐Е鎽歌惤鐐圭殑 View锛岃В鏋愬嚭瀵瑰簲 App锛屾墦鏂姩鐢荤洿鎺ュ紑瀹?
                                        try {
                                            Activity act = (Activity) p.thisObject;
                                            View hit = findHitView(act.getWindow().getDecorView(), tx, ty);
                                            if (hit != null) {
                                                log("clickguard: hit view=" + hit.getClass().getName()
                                                        + " tag=" + hit.getTag()
                                                        + " desc=" + hit.getContentDescription());
                                                pkg = pkgFromView(hit);
                                                log("clickguard: hit pkg=" + pkg);
                                            }
                                        } catch (Throwable t) {
                                            log("clickguard hit err " + t);
                                        }
                                    }
                                    if (pkg != null && !pkg.isEmpty()) {
                                        // ������������������������������������������������������������������������
                                        Object gp = lastGp;
                                        if (gp != null) {
                                            try {
                                                XposedHelpers.callMethod(gp, "finishAppToHomeIfNeeded", Boolean.TRUE);
                                                log("clickguard: force finish anim for " + pkg);
                                            } catch (Throwable t) {
                                                log("clickguard: finish anim err " + t);
                                            }
                                        }
                                        if (p.thisObject instanceof Activity) {
                                            Activity a = (Activity) p.thisObject;
                                            Intent i = a.getPackageManager().getLaunchIntentForPackage(pkg);
                                            if (i != null) {
                                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                                                a.startActivity(i);
                                                clickBlockUntil = 0;
                                                log("clickguard: launch " + pkg + " on anim tap");
                                            } else {
                                                log("clickguard: no launch intent for " + pkg);
                                            }
                                        }
                                    } else {
                                        log("clickguard: tap outside anim icon -> swallow (do not open other apps)");
                                    }
                                }
                            } catch (Throwable t) {
                                log("clickguard launch err " + t);
                            }
                            p.setResult(Boolean.TRUE);
                            log("clickguard: consume activity touch during home anim");
                        }
                    }
                });
                log("hooked Activity.dispatchTouchEvent (touch guard)");
            } catch (Throwable t) {
                log("touch guard FAILED " + t);
            }
        } catch (Throwable t) {
            log("hookClickGuard FAILED " + t);
        }
    }

    /** ������������������VivoFloatingIconView ������������������������������������������������� */
    private static boolean isFloatingOverlay(View v) {
        String n = v.getClass().getName();
        return n.contains("FloatingIconView") || n.contains("floatingicon");
    }

    /** 鍦?DecorView 閲屾壘瑙︽懜钀界偣涓嬫渶娣辩殑 View锛堣€冭檻 ViewGroup 鐨勬樉绀哄尯鍩?鍙樻崲锛?*/
    private static View findHitView(View root, float x, float y) {
        if (root == null || !root.isShown() || isFloatingOverlay(root)) {
            return null;
        }
        Rect r = new Rect();
        if (!root.getGlobalVisibleRect(r)) {
            return null;
        }
        if (x < r.left || x >= r.right || y < r.top || y >= r.bottom) {
            return null;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View child = g.getChildAt(i);
                if (isFloatingOverlay(child)) {
                    continue;
                }
                View hit = findHitView(child, x, y);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return root;
    }

    /** 浠庡浘鏍囩殑 View / tag 閲岃В鏋愬簲鐢ㄥ寘鍚嶏紙涓嶅悓 launcher 鐗堟湰瀛楁涓嶅悓锛屽敖閲忓璇曪級 */
    private static String pkgFromView(View v) {
        String p = pkgFromObject(v.getTag());
        if (p != null) {
            return p;
        }
        for (String fn : new String[]{"mInfo", "mItemInfo", "mShortcutInfo", "info", "mTag"}) {
            try {
                p = pkgFromObject(XposedHelpers.getObjectField(v, fn));
                if (p != null) {
                    return p;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String pkgFromObject(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof ComponentName) {
            return ((ComponentName) o).getPackageName();
        }
        for (String mn : new String[]{"getTargetComponent", "getComponentName", "getIntent"}) {
            try {
                Object r = XposedHelpers.callMethod(o, mn);
                if (r instanceof ComponentName) {
                    return ((ComponentName) r).getPackageName();
                }
                if (r instanceof Intent) {
                    ComponentName cn = ((Intent) r).getComponent();
                    if (cn != null) {
                        return cn.getPackageName();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        for (String fn : new String[]{"targetComponent", "componentName", "intent"}) {
            try {
                Object r = XposedHelpers.getObjectField(o, fn);
                if (r instanceof ComponentName) {
                    return ((ComponentName) r).getPackageName();
                }
                if (r instanceof Intent) {
                    ComponentName cn = ((Intent) r).getComponent();
                    if (cn != null) {
                        return cn.getPackageName();
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

                            // 鍔ㄧ敾缁撴潫鏃惰ˉ涓€娆″浘鏍囨敹灏撅紙nosf 涓?onAnimationEnd 鐨勬敹鍥炬爣鍒嗘敮琚烦杩囷紝
    private static void finishIconAtEnd(String tag) {
        try {
            Object r5 = lastR5;
            if (r5 == null) {
                return;
            }
            Object iconHelper = null;
            for (String fn : new String[]{"f", "mIconHelper", "f1478f"}) {
                try {
                    iconHelper = XposedHelpers.getObjectField(r5, fn);
                    if (iconHelper != null) {
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
            if (iconHelper == null) {
                log("iconfix end[" + tag + "]: iconHelper NULL");
                return;
            }
            try {
                XposedHelpers.callMethod(iconHelper, "g", Boolean.FALSE, Boolean.TRUE, tag);
                log("iconfix end[" + tag + "]: g(false,true) ok");
            } catch (Throwable t) {
                log("iconfix end[" + tag + "]: g err " + t);
            }
        } catch (Throwable t) {
            log("iconfix end err " + t);
        }
    }

    private static volatile boolean r5Dumped;
    private static final java.util.Set<String> DUMPED = new java.util.HashSet<>();

    /** 涓€娆℃€ф妸瑁呮満 APK 閲岀殑鐪熷疄瀛楁/鏂规硶绛惧悕鎵撳嚭鏉ワ紙鍙嶇紪璇戞簮涓庤鏈虹増鏈笉涓€鑷达紝瀛楁鍚嶄笉鍙俊锛?*/
    private static void dumpOnce(Class<?> c, String tag) {
        if (c == null || DUMPED.contains(tag)) {
            return;
        }
        DUMPED.add(tag);
        try {
            log("=== " + tag + " DUMP: " + c.getName() + " ===");
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                log("  F " + f.getType().getSimpleName() + " " + f.getName());
            }
            int n = 0;
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (n++ > 45) {
                    log("  ... (more)");
                    break;
                }
                StringBuilder sb = new StringBuilder("  M ").append(m.getName()).append('(');
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(ps[i].getSimpleName());
                }
                sb.append(") -> ").append(m.getReturnType().getSimpleName());
                log(sb.toString());
            }
            log("=== " + tag + " DUMP END ===");
        } catch (Throwable t) {
            log(tag + " dump err " + t);
        }
    }

    /** ���������?*/
    private static void dumpR5Once(Object r5) {
        if (r5 == null || r5Dumped) {
            return;
        }
        r5Dumped = true;
        dumpOnce(r5.getClass(), "R5");
    }

    /** ��������������������������?"?"���������� */
    private static Object objOr(Object o, String field) {
        if (o == null) {
            return "?";
        }
        try {
            return String.valueOf(XposedHelpers.getObjectField(o, field));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String boolOr(Object o, String field) {
        if (o == null) {
            return "?";
        }
        try {
            return String.valueOf(XposedHelpers.getBooleanField(o, field));
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String callers(int n) {
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder sb = new StringBuilder();
        int start = 2;
        for (int i = start; i < st.length && i < start + n; i++) {
            sb.append("  at ").append(st[i].getClassName()).append('.')
                    .append(st[i].getMethodName()).append('(')
                    .append(st[i].getLineNumber()).append(")\n");
        }
        return sb.toString();
    }

    /**
     * 琛ヤ竴娆?controller.finishWithMode(toHome, leaveHint, null, mode=2, null)銆?
     * 杩欐槸 RECENTS 璺緞鐢ㄧ殑閭ｄ釜 shell 鏂规硶锛屾湰鏈?shell 纭疄瀹炵幇浜嗗畠锛?
     * 鑰?HOME 璺緞鐢ㄧ殑 controller.finish(...) 鍦ㄦ湰鏈烘槸绌鸿浆銆?
     */
    private static void scheduleFinishWithMode(final Object vrc, final boolean toHome,
                                               final boolean leaveHint, int delay) {
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX finishWithMode(toHome=" + toHome + " mode=2)");
                    XposedHelpers.callMethod(vrc, "finishWithMode",
                            Boolean.valueOf(toHome), Boolean.valueOf(leaveHint),
                            null, Integer.valueOf(2), null);
                } catch (Throwable t) {
                    log("FIX finishWithMode err " + t);
                }
            }
        }, delay);
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX finishWithMode re-assert");
                    XposedHelpers.callMethod(vrc, "finishWithMode",
                            Boolean.valueOf(toHome), Boolean.valueOf(leaveHint),
                            null, Integer.valueOf(2), null);
                } catch (Throwable t) {
                    log("FIX finishWithMode2 err " + t);
                }
            }
        }, delay + 800L);
    }

    /** 鍔ㄧ敾缁撴潫鍚庯紝鎶?recents 杈撳叆娑堣垂鑰呭叧鎺夛紙璋冪敤 VRC.setInputConsumerEnabled(false)锛?*/
    private static void scheduleSetEnabled(final Object vrc, int delay, final String tag) {
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX vrc.setInputConsumerEnabled(false) [" + tag + "]");
                    XposedHelpers.callMethod(vrc, "setInputConsumerEnabled", Boolean.FALSE);
                } catch (Throwable t) {
                    log("FIX vrc err " + t);
                }
            }
        }, delay);
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX vrc re-assert setInputConsumerEnabled(false) [" + tag + "]");
                    XposedHelpers.callMethod(vrc, "setInputConsumerEnabled", Boolean.FALSE);
                } catch (Throwable t) {
                    log("FIX vrc2 err " + t);
                }
            }
        }, delay + 700L);
    }

    /** 寤惰繜璋冪敤 controller.m(false, tag)锛屽苟鍦ㄧ◢鍚庡啀娆℃柇瑷€ */
    private static void scheduleDisable(final Object ctl, int delay, final String tag) {
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX calling setInputConsumerEnabled(false) [" + tag + "]");
                    XposedHelpers.callMethod(ctl, "m", Boolean.FALSE, "probeFix");
                } catch (Throwable t) {
                    log("FIX err " + t);
                }
            }
        }, delay);
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    log("FIX re-assert setInputConsumerEnabled(false) [" + tag + "]");
                    XposedHelpers.callMethod(ctl, "m", Boolean.FALSE, "probeFix2");
                } catch (Throwable t) {
                    log("FIX2 err " + t);
                }
            }
        }, delay + 700L);
    }

    // ================= 2026-11-08: 妗岄潰鍥炬爣灏哄璇婃柇/淇 =================

    private static String iconTitle(Object iconView) {
        try {
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            if (info == null) {
                return "?";
            }
            Object t = XposedHelpers.callMethod(info, "getTitle");
            return String.valueOf(t);
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String drawableInfo(Object d) {
        if (d == null) {
            return "null";
        }
        try {
            Drawable dr = (Drawable) d;
            Rect b = dr.getBounds();
            return dr.getClass().getName()
                    + "[intr=" + dr.getIntrinsicWidth() + "x" + dr.getIntrinsicHeight()
                    + ",bounds=" + (b == null ? "null" : b.width() + "x" + b.height()) + "]";
        } catch (Throwable t) {
            return "err:" + t;
        }
    }

    private static int cfgInt(String k, int def) {
        try {
            String s = cfg().get(k);
            if (s == null || s.isEmpty()) {
                return def;
            }
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }
    /** cfg seticonscale: content scale of the fixed "Settings" icon (replayWithArt only). */
    private static float cfgSetIconScale() {
        float def = 0.63f;
        try {
            String s = cfgStr("seticonscale", null);
            if (s == null || s.isEmpty()) {
                return def;
            }
            float v = Float.parseFloat(s.trim());
            if (Float.isNaN(v) || v < 0.30f || v > 0.95f) {
                return def;
            }
            return v;
        } catch (Throwable t) {
            return def;
        }
    }

    /**
     * ��������������?�����/��������€�������������������� vivo �����������?
     * 鍋氭硶锛氱敤 vivo 浣嶅浘杈圭紭鍙栫洏瀛愬簳鑹查摵婊¤挋鐗堬紝鍐嶆妸 vivo 浣嶅浘鏁翠綋缂╁埌 0.85 灞呬腑鍙犱笂鍘伙紝
     * 鏈€鍚庡鍥?vivo 鐨?alpha 钂欑増 鈥斺€?鐩樺瓙灏哄涓嶅彉銆佸浘褰㈠彉灏忥紝涓嶄細琚銆?
     */
    private static Object shrinkVectorArtwork(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (vivo == null || vivo.isRecycled() || vivo.getWidth() != 198) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            Object raw = RAW_ICON_CACHE.get(pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                Drawable d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                raw = d == null ? Boolean.FALSE : d;
                RAW_ICON_CACHE.put(pkg, raw);
            }
            if (!(raw instanceof android.graphics.drawable.VectorDrawable)) {
                return null;
            }
            int w = vivo.getWidth(), h = vivo.getHeight();
            int[] px = new int[w * h];
            vivo.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            // ������������������������������������€����������������€�����/�����������?
            java.util.HashMap<Integer, Integer> hist = new java.util.HashMap<>();
            for (int y = minY; y <= maxY; y++) {
                int row = y * w;
                for (int x = minX; x <= maxX; x++) {
                    int col = px[row + x];
                    if ((col >>> 24) > 240) {
                        int key = ((col >> 19) & 0x1f) << 10 | ((col >> 11) & 0x1f) << 5 | ((col >> 3) & 0x1f);
                        Integer n = hist.get(key);
                        hist.put(key, n == null ? 1 : n + 1);
                    }
                }
            }
            if (hist.isEmpty()) {
                return null;
            }
            int bestKey = 0, bestN = -1;
            for (Map.Entry<Integer, Integer> en : hist.entrySet()) {
                if (en.getValue() > bestN) {
                    bestN = en.getValue();
                    bestKey = en.getKey();
                }
            }
            // ����������������������������
            int sr = 0, sg2 = 0, sb = 0, sn = 0;
            for (int y = minY; y <= maxY; y++) {
                int row = y * w;
                for (int x = minX; x <= maxX; x++) {
                    int col = px[row + x];
                    if ((col >>> 24) > 240) {
                        int key = ((col >> 19) & 0x1f) << 10 | ((col >> 11) & 0x1f) << 5 | ((col >> 3) & 0x1f);
                        if (key == bestKey) {
                            sr += (col >> 16) & 0xff;
                            sg2 += (col >> 8) & 0xff;
                            sb += col & 0xff;
                            sn++;
                        }
                    }
                }
            }
            int plate = sn == 0 ? 0xff888888 : (0xff000000 | ((sr / sn) << 16) | ((sg2 / sn) << 8) | (sb / sn));
            float scale = 0.85f;
            try {
                String s = cfg().get("iconvecscale");
                if (s != null) {
                    scale = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            android.graphics.Paint paint = new android.graphics.Paint();
            paint.setColor(plate);
            c.drawRect(0, 0, w, h, paint);
            // ����������������������������������?������?������������������������������������������?
            int pr = (plate >> 16) & 0xff, pg = (plate >> 8) & 0xff, pb = plate & 0xff;
            int[] glyphPx = new int[w * h];
            for (int i = 0; i < w * h; i++) {
                int col = px[i];
                if ((col >>> 24) <= 200) {
                    continue;
                }
                int d = Math.abs(((col >> 16) & 0xff) - pr)
                        + Math.abs(((col >> 8) & 0xff) - pg)
                        + Math.abs((col & 0xff) - pb);
                if (d > 60) {
                    glyphPx[i] = col;
                }
            }
            Bitmap glyph = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            glyph.setPixels(glyphPx, 0, w, 0, 0, w, h);
            float bw = maxX - minX + 1, bh = maxY - minY + 1;
            float dx = (bw - bw * scale) / 2f;
            float dy = (bh - bh * scale) / 2f;
            android.graphics.Rect srcR = new android.graphics.Rect(0, 0, w, h);
            android.graphics.RectF dstR = new android.graphics.RectF(
                    minX + dx, minY + dy, minX + dx + bw * scale, minY + dy + bh * scale);
            android.graphics.Paint bp = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(glyph, srcR, dstR, bp);
            android.graphics.Paint mp = new android.graphics.Paint();
            mp.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
            c.drawBitmap(vivo, 0, 0, mp);
            Class<?> appCls = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            Object app2 = XposedHelpers.callStaticMethod(appCls, "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONVEC err " + t);
            return null;
        }
    }

    private static void addColor(java.util.List<Integer> list, int[] px, int w, int x, int y) {
        int c = px[y * w + x];
        if ((c >>> 24) > 200) {
            list.add(c);
        }
    }

    /** 鍖哄煙鍐呭嚭鐜版鏁版渶澶氱殑棰滆壊锛?bit 閲忓寲鍚庡彇璇ユ《骞冲潎鑹诧級 */
    private static int modeColor(int[] px, int w, int h, int minX, int minY, int maxX, int maxY) {
        java.util.HashMap<Integer, Integer> hist = new java.util.HashMap<>();
        for (int y = minY; y <= maxY; y++) {
            int row = y * w;
            for (int x = minX; x <= maxX; x++) {
                int col = px[row + x];
                if ((col >>> 24) > 240) {
                    int key = ((col >> 19) & 0x1f) << 10 | ((col >> 11) & 0x1f) << 5 | ((col >> 3) & 0x1f);
                    Integer n = hist.get(key);
                    hist.put(key, n == null ? 1 : n + 1);
                }
            }
        }
        if (hist.isEmpty()) {
            return 0xff888888;
        }
        int bestKey = 0, bestN = -1;
        for (Map.Entry<Integer, Integer> en : hist.entrySet()) {
            if (en.getValue() > bestN) {
                bestN = en.getValue();
                bestKey = en.getKey();
            }
        }
        int sr = 0, sg = 0, sb = 0, sn = 0;
        for (int y = minY; y <= maxY; y++) {
            int row = y * w;
            for (int x = minX; x <= maxX; x++) {
                int col = px[row + x];
                if ((col >>> 24) > 240) {
                    int key = ((col >> 19) & 0x1f) << 10 | ((col >> 11) & 0x1f) << 5 | ((col >> 3) & 0x1f);
                    if (key == bestKey) {
                        sr += (col >> 16) & 0xff;
                        sg += (col >> 8) & 0xff;
                        sb += col & 0xff;
                        sn++;
                    }
                }
            }
        }
        if (sn == 0) {
            return 0xff888888;
        }
        return 0xff000000 | ((sr / sn) << 16) | ((sg / sn) << 8) | (sb / sn);
    }

    private static int medianColor(java.util.List<Integer> list) {
        int[] r = new int[list.size()], g = new int[list.size()], b = new int[list.size()];
        for (int i = 0; i < list.size(); i++) {
            int c = list.get(i);
            r[i] = (c >> 16) & 0xff;
            g[i] = (c >> 8) & 0xff;
            b[i] = c & 0xff;
        }
        java.util.Arrays.sort(r);
        java.util.Arrays.sort(g);
        java.util.Arrays.sort(b);
        int m = list.size() / 2;
        return 0xff000000 | (r[m] << 16) | (g[m] << 8) | b[m];
    }

    /** �������������������������������?scale�������������������?*/
    private static Object scaleCellBitmap(Object drawable, float scale, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cw = maxX - minX + 1, ch = maxY - minY + 1;
            int nw = Math.round(cw * scale), nh = Math.round(ch * scale);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            android.graphics.Paint paint = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            android.graphics.Rect srcR = new android.graphics.Rect(minX, minY, maxX + 1, maxY + 1);
            int left = minX + (cw - nw) / 2;
            int top = minY + (ch - nh) / 2;
            android.graphics.Rect dstR = new android.graphics.Rect(left, top, left + nw, top + nh);
            c.drawBitmap(src, srcR, dstR, paint);
            Class<?> appCls = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            Object app = XposedHelpers.callStaticMethod(appCls, "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final Map<String, Object> RAW_ICON_CACHE = new HashMap<>();

    /**
     * vivo 鍦嗚椋庢牸浼氭妸銆屾暣鍧椾笉閫忔槑鐨勮€佸紡鍥炬爣銆嶆斁澶ц鍒囷紙QQ 浼侀箙澶磋鍒囷級銆?
     * 杩欓噷鐢?PackageManager 鐨勫師濮嬪浘鏍囧湪鍚屼竴浣嶇疆閲嶇敾涓€閬嶏紝鍐嶇敤 vivo 閭ｅ紶鍥惧綋 alpha 钂欑増锛?
     * ����������������?+ vivo �������������������?
     */
    /** 鍙栧洓鏉¤竟涓偣鍐呬晶 8x8 鐨勫钩鍧囪壊锛涘洓鐐规帴杩戞墠杩斿洖锛屽惁鍒?0锛堝渾瑙掑浘鏍囧洓瑙掗€忔槑锛岀敤涓嶄簡 cornerColor锛?*/
    private static int edgePlateColor(int[] px, int w, int h) {
        int inset = 12;
        int[][] pts = {{w / 2 - 4, inset}, {w / 2 - 4, h - inset - 8},
                {inset, h / 2 - 4}, {w - inset - 8, h / 2 - 4}};
        int[] cols = new int[pts.length];
        for (int i = 0; i < pts.length; i++) {
            int sr = 0, sg = 0, sb = 0, n = 0;
            for (int y = pts[i][1]; y < pts[i][1] + 8; y++) {
                for (int x = pts[i][0]; x < pts[i][0] + 8; x++) {
                    if (x < 0 || y < 0 || x >= w || y >= h) {
                        continue;
                    }
                    int c = px[y * w + x];
                    if ((c >>> 24) < 240) {
                        continue;
                    }
                    sr += (c >> 16) & 0xff;
                    sg += (c >> 8) & 0xff;
                    sb += c & 0xff;
                    n++;
                }
            }
            if (n < 32) {
                return 0;
            }
            cols[i] = 0xff000000 | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
        }
        int r0 = (cols[0] >> 16) & 0xff, g0 = (cols[0] >> 8) & 0xff, b0 = cols[0] & 0xff;
        for (int i = 1; i < cols.length; i++) {
            int d = Math.abs(((cols[i] >> 16) & 0xff) - r0)
                    + Math.abs(((cols[i] >> 8) & 0xff) - g0)
                    + Math.abs((cols[i] & 0xff) - b0);
            if (d > 30) {
                return 0;
            }
        }
        return cols[0];
    }

    /**
     * �����/���������� �?���������� + ����������������������������������� vivo �����������?
     * ���������������������������������������������������������������������€?
     */
    private static Drawable plateShrinkToBitmap(Drawable d, ClassLoader cl) {
        try {
            float scale = 0.85f;
            try {
                String s = cfg().get("iconvecinscale");
                if (s != null) {
                    scale = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            int n = 240;
            Bitmap bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, n, n);
            d.draw(c);
            int[] px = new int[n * n];
            bmp.getPixels(px, 0, n, 0, 0, n, n);
            int plate = edgePlateColor(px, n, n);
            if (plate == 0) {
                return null;
            }
            int pr = (plate >> 16) & 0xff, pg = (plate >> 8) & 0xff, pb = plate & 0xff;
            int[] glyph = new int[n * n];
            int gMinX = n, gMinY = n, gMaxX = -1, gMaxY = -1;
            for (int y = 0; y < n; y++) {
                int row = y * n;
                for (int x = 0; x < n; x++) {
                    int col = px[row + x];
                    if ((col >>> 24) <= 200) {
                        continue;
                    }
                    int dd = Math.abs(((col >> 16) & 0xff) - pr)
                            + Math.abs(((col >> 8) & 0xff) - pg)
                            + Math.abs((col & 0xff) - pb);
                    if (dd > 30) {
                        glyph[row + x] = col;
                        if (x < gMinX) gMinX = x;
                        if (x > gMaxX) gMaxX = x;
                        if (y < gMinY) gMinY = y;
                        if (y > gMaxY) gMaxY = y;
                    }
                }
            }
            if (gMaxX < 0) {
                return null;
            }
            if ((gMaxX - gMinX + 1) >= n * 0.98f || (gMaxY - gMinY + 1) >= n * 0.98f) {
                return null; // 图形铺满，分不出盘子
            }
            Bitmap glyphBmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            glyphBmp.setPixels(glyph, 0, n, 0, 0, n, n);
            Bitmap out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Paint fill = new android.graphics.Paint();
            fill.setColor(plate);
            oc.drawRect(0, 0, n, n, fill);
            float cx = n / 2f, cy = n / 2f;
            android.graphics.RectF dst = new android.graphics.RectF(
                    cx - n * scale / 2f, cy - n * scale / 2f,
                    cx + n * scale / 2f, cy + n * scale / 2f);
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            oc.drawBitmap(glyphBmp, new android.graphics.Rect(0, 0, n, n), dst, bp);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            return new android.graphics.drawable.BitmapDrawable(res, out);
        } catch (Throwable t) {
            log("ICONVECIN err " + t);
            return null;
        }
    }

    /**
     * ����������vivo ���������� 240 ��������������?8.75%�����198���€?
     * 杩欓噷鎶婂師濮嬪浘鏍囩缉鍒?0.825 灞呬腑鏀捐繘 240 鐢诲竷銆佸洓鍛ㄧ敤鍥炬爣鑷韩杈圭紭鑹插～婊★紝
     * 璁╄鍒囨濂借鍒板～鍏呰竟锛屽浘褰竴鐐逛笉鎺夛紱鍐嶇敱 E6 鐨?iconfinalscale 鏁翠綋缂╁皬鐣欑櫧銆?
     */
    private static Drawable cropCompensate(Drawable d, ClassLoader cl) {
        try {
            float inner = 0.825f;
            try {
                String s = cfg().get("iconcropinner");
                if (s != null) {
                    inner = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            int n = 240;
            Bitmap src = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas sc = new Canvas(src);
            d.setBounds(0, 0, n, n);
            d.draw(sc);
            int[] px = new int[n * n];
            src.getPixels(px, 0, n, 0, 0, n, n);
            int size = Math.round(n * inner);
            int off = (n - size) / 2;
            android.graphics.Rect full = new android.graphics.Rect(0, 0, n, n);
            android.graphics.Rect innerRect = new android.graphics.Rect(off, off, off + size, off + size);
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            Bitmap out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            if (d instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                // �€�������������������������������� vivo ���������������������������������������������
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) d;
                Drawable bg = null, fg = null;
                try {
                    bg = ai.getBackground();
                    fg = ai.getForeground();
                } catch (Throwable ignored) {
                }
                if (bg == null || fg == null) {
                    return null;
                }
                // ���������������"������?���������� vivo ����������
                Bitmap bgProbe = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888);
                Canvas bgc = new Canvas(bgProbe);
                bg.setBounds(0, 0, 32, 32);
                bg.draw(bgc);
                if (contentRatio(bgProbe) < 0.95f) {
                    return null;
                }
                bg.setBounds(full);
                bg.draw(oc);
                float adInner = 0.95f;
                try {
                    String s = cfg().get("iconadaptiveinner");
                    if (s != null) {
                        adInner = Float.parseFloat(s.trim());
                    }
                } catch (Throwable ignored) {
                }
                int adSize = Math.round(n * adInner);
                int adOff = (n - adSize) / 2;
                fg.setBounds(adOff, adOff, adOff + adSize, adOff + adSize);
                fg.draw(oc);
            } else if (d instanceof android.graphics.drawable.BitmapDrawable) {
                // ��������������������������?�?������������������"���������?���€€�����"������€����������"
                int plate = cornerColor(px, n, n);
                if (plate == 0) {
                    int c = px[4 * n + n / 2];
                    if ((c >>> 24) > 240) {
                        plate = c;
                    }
                }
                if (plate == 0) {
                    plate = modeColor(px, n, n, 0, 0, n - 1, n - 1);
                }
                if (plate == 0) {
                    return null;
                }
                android.graphics.Paint fill = new android.graphics.Paint();
                fill.setColor(plate);
                oc.drawRect(0, 0, n, n, fill);
                oc.drawBitmap(src, full, innerRect, bp);
            } else {
                return null;
            }
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            return new android.graphics.drawable.BitmapDrawable(res, out);
        } catch (Throwable t) {
            log("ICONCROP err " + t);
            return null;
        }
    }

    /** ���������� �?�€������������������� vivo ���������������������?*/
    private static Drawable vectorToBitmap(Drawable d, ClassLoader cl) {
        try {
            if (!(d instanceof android.graphics.drawable.VectorDrawable)) {
                return null;
            }
            int size = 240;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, size, size);
            d.draw(c);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            return new android.graphics.drawable.BitmapDrawable(res, bmp);
        } catch (Throwable t) {
            log("ICONVECBMP err " + t);
            return null;
        }
    }

    /**
     * ��������������?vivo ����������������?�?������������������������€����������€���€?
     * 宸埆澶?鈬?vivo 鎶婂浘鏍囨斁澶?瑁佸垏浜?鈬?鐢ㄥ師濮嬪浘鎸?artScale 閲嶇敾 + 濂?vivo 鐨?alpha 钂欑増銆?
     * ����?�?vivo ��������������������������������������������?
     */
    private static Object autoFixIfZoomed(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (vivo == null || vivo.isRecycled()) {
                return null;
            }
            int w = vivo.getWidth(), h = vivo.getHeight();
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            Object raw = RAW_ICON_CACHE.get(pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                Drawable d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                raw = d == null ? Boolean.FALSE : d;
                RAW_ICON_CACHE.put(pkg, raw);
            }
            if (!(raw instanceof Drawable)) {
                return null;
            }
            Drawable rd = (Drawable) raw;
            if (rd instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                return null; // �€�������������� vivo������?
            }
            if (!(rd instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            // ������������������������€�?
            Bitmap rawBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas rc = new Canvas(rawBmp);
            rd.setBounds(0, 0, w, h);
            rd.draw(rc);
            int[] vp = new int[w * h], rp = new int[w * h];
            vivo.getPixels(vp, 0, w, 0, 0, w, h);
            rawBmp.getPixels(rp, 0, w, 0, 0, w, h);

            // 鍙鐞?鑰佸紡鏁村潡浣嶅浘 + 鍥涜鍚岃壊"鐨勫浘鏍囷紙QQ 杩欑被锛夛紝鍏跺畠涓€寰嬩笉鍔?
            int plateRaw = cornerColor(rp, w, h);
            if (plateRaw == 0) {
                return null;
            }
            float rawArt = artRatio(rp, w, h);
            float vivoArt = artRatio(vp, w, h);
            if (cfgInt("iconlog", 1) != 0) {
                log(String.format(Locale.US, "ICONAUTO %s raw=%.2f vivo=%.2f",
                        iconTitle(iconView), rawArt, vivoArt));
            }
            if (rawArt <= 0.05f || vivoArt <= 0.05f) {
                return null;
            }
            float zoom = vivoArt / rawArt;
            float zoomTh = 1.12f;
            try {
                String s = cfg().get("iconautozoom");
                if (s != null) {
                    zoomTh = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            // �������������������������������������������= ������
            boolean clipped = false;
            int plateV = modeColor(vp, w, h, 0, 0, w - 1, h - 1);
            int tv = -1, bv = -1;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if ((vp[y * w + x] >>> 24) > 10) {
                        if (tv < 0) tv = y;
                        bv = y;
                    }
                }
            }
            if (tv >= 0 && bv > tv) {
                int pr2 = (plateV >> 16) & 0xff, pg2 = (plateV >> 8) & 0xff, pb2 = plateV & 0xff;
                for (int y = tv; y <= tv + 1 && !clipped; y++) {
                    for (int x = 0; x < w; x++) {
                        int c = vp[y * w + x];
                        if ((c >>> 24) > 200 && colorDist(c, pr2, pg2, pb2) > 60) {
                            clipped = true;
                            break;
                        }
                    }
                }
                for (int y = bv - 1; y <= bv && !clipped; y++) {
                    for (int x = 0; x < w; x++) {
                        int c = vp[y * w + x];
                        if ((c >>> 24) > 200 && colorDist(c, pr2, pg2, pb2) > 60) {
                            clipped = true;
                            break;
                        }
                    }
                }
            }
            if (cfgInt("iconlog", 1) != 0) {
                log(String.format(Locale.US, "ICONAUTO %s raw=%.2f vivo=%.2f zoom=%.2f clipped=%s",
                        iconTitle(iconView), rawArt, vivoArt, zoom, clipped));
            }
            if (!clipped && zoom < zoomTh) {
                return null;
            }
            float art = 0.62f;
            try {
                String s = cfg().get("iconautoscale");
                if (s != null) {
                    art = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            android.graphics.Rect full = new android.graphics.Rect(0, 0, w, h);
            if (rd instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) rd;
                Drawable bg = null, fg = null;
                try {
                    bg = ai.getBackground();
                    fg = ai.getForeground();
                } catch (Throwable ignored) {
                }
                if (bg != null && fg != null) {
                    bg.setBounds(full);
                    bg.draw(c);
                    int size = Math.round(Math.min(w, h) * 0.50f);
                    int left = (w - size) / 2, top = (h - size) / 2;
                    fg.setBounds(left, top, left + size, top + size);
                    fg.draw(c);
                }
            }
            if (out.getPixel(0, 0) == 0) {
                // ������������������������������������?+ ����������
                int plate = cornerColor(rp, w, h);
                if (plate != 0) {
                    android.graphics.Paint fill = new android.graphics.Paint();
                    fill.setColor(plate);
                    c.drawRect(0, 0, w, h, fill);
                }
                int size = Math.round(Math.min(w, h) * art);
                int left = (w - size) / 2, top = (h - size) / 2;
                android.graphics.Paint bp = new android.graphics.Paint(
                        android.graphics.Paint.FILTER_BITMAP_FLAG);
                c.drawBitmap(rawBmp, full, new android.graphics.Rect(left, top, left + size, top + size), bp);
            }
            android.graphics.Paint mp = new android.graphics.Paint();
            mp.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
            c.drawBitmap(vivo, 0, 0, mp);
            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONAUTO err " + t);
            return null;
        }
    }

    /** ���������������������€����������������������������������� bbox ����� / ���������� */
    private static int colorDist(int c, int r, int g, int b) {
        return Math.abs(((c >> 16) & 0xff) - r)
                + Math.abs(((c >> 8) & 0xff) - g)
                + Math.abs((c & 0xff) - b);
    }

    private static float artRatio(int[] px, int w, int h) {
        int plate = modeColor(px, w, h, 0, 0, w - 1, h - 1);
        int pr = (plate >> 16) & 0xff, pg = (plate >> 8) & 0xff, pb = plate & 0xff;
        int minX = w, maxX = -1;
        int count = 0;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int c = px[row + x];
                if ((c >>> 24) <= 200) {
                    continue;
                }
                count++;
                int d = Math.abs(((c >> 16) & 0xff) - pr)
                        + Math.abs(((c >> 8) & 0xff) - pg)
                        + Math.abs((c & 0xff) - pb);
                if (d > 60) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
        }
        if (maxX < 0 || count == 0) {
            return 0f;
        }
        return (maxX - minX + 1) / (float) w;
    }

    /** �������������cfg iconpkgs���€���������������?= ����� */
    private static boolean pkgAllowed(String pkg) {
        String list = cfg().get("iconpkgs");
        if (list == null || list.trim().isEmpty()) {
            return true;
        }
        for (String s : list.split(",")) {
            if (s.trim().equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static Object remaskFromRawIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (vivo == null || vivo.isRecycled()) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            if (!pkgAllowed(pkg)) {
                return null;
            }
            // ��?workspace��container=-100����� 198 ����������Dock/�����������?vivo �����
            try {
                long container = ((Number) XposedHelpers.callMethod(info, "b")).longValue();
                if (container != -100) {
                    return null;
                }
            } catch (Throwable t) {
                return null;
            }
            Object raw = RAW_ICON_CACHE.get(pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                Drawable d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                if (d == null) {
                    RAW_ICON_CACHE.put(pkg, Boolean.FALSE);
                    return null;
                }
                raw = d;
                RAW_ICON_CACHE.put(pkg, raw);
            }
            if (!(raw instanceof Drawable)) {
                return null;
            }
            Drawable rd = (Drawable) raw;
            if (vivo.getWidth() != 198) {
                return null;
            }
            boolean adaptive = rd instanceof android.graphics.drawable.AdaptiveIconDrawable;
            if (!adaptive && !(rd instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            if (!adaptive) {
                Bitmap probe = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888);
                Canvas pc = new Canvas(probe);
                rd.setBounds(0, 0, 240, 240);
                rd.draw(pc);
                if (contentRatio(probe) < 0.99f) {
                    return null; // ������������������������������?
                }
            }
            // vivo 鍥炬爣鐨勫唴瀹?bbox锛? 钂欑増鑼冨洿锛?
            int w = vivo.getWidth(), h = vivo.getHeight();
            int[] px = new int[w * h];
            vivo.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            if (adaptive) {
                // �€���������������������� + ��������������������������������?
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) rd;
                Drawable bg = null, fg = null;
                try {
                    bg = ai.getBackground();
                    fg = ai.getForeground();
                } catch (Throwable ignored) {
                }
                android.graphics.Rect box = new android.graphics.Rect(minX, minY, maxX + 1, maxY + 1);
                if (bg != null) {
                    bg.setBounds(box);
                    bg.draw(c);
                }
                if (fg != null) {
                    fg.setBounds(box);
                    fg.draw(c);
                }
                if (bg == null && fg == null) {
                    rd.setBounds(box);
                    rd.draw(c);
                }
            } else {
                // �����������������������������?����������"������������������������������"�����"�?
                // 鐩樺瓙閾烘弧銆佸浘褰㈢缉鍒?artScale 鈥斺€?閬垮厤 vivo 鎶婃暣骞呭浘鏀惧ぇ瑁佸垏銆?
                // �����������������������/������������������€?
                int rw = 240, rh = 240;
                Bitmap rawBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
                Canvas rawC = new Canvas(rawBmp);
                rd.setBounds(0, 0, rw, rh);
                rd.draw(rawC);
                int[] rawPx = new int[rw * rh];
                rawBmp.getPixels(rawPx, 0, rw, 0, 0, rw, rh);
                int plate = cornerColor(rawPx, rw, rh);
                boolean separable = false;
                int gMinX = rw, gMinY = rh, gMaxX = -1, gMaxY = -1;
                int pr = 0, pg = 0, pb = 0;
                if (plate != 0) {
                    pr = (plate >> 16) & 0xff;
                    pg = (plate >> 8) & 0xff;
                    pb = plate & 0xff;
                    for (int y = 0; y < rh; y++) {
                        int row = y * rw;
                        for (int x = 0; x < rw; x++) {
                            int col = rawPx[row + x];
                            if ((col >>> 24) <= 200) {
                                continue;
                            }
                            int d = Math.abs(((col >> 16) & 0xff) - pr)
                                    + Math.abs(((col >> 8) & 0xff) - pg)
                                    + Math.abs((col & 0xff) - pb);
                            if (d > 50) {
                                if (x < gMinX) gMinX = x;
                                if (x > gMaxX) gMaxX = x;
                                if (y < gMinY) gMinY = y;
                                if (y > gMaxY) gMaxY = y;
                            }
                        }
                    }
                    separable = gMaxX >= 0
                            && (gMaxX - gMinX + 1) < rw * 0.96f
                            && (gMaxY - gMinY + 1) < rh * 0.96f;
                }
                if (!separable) {
                    rd.setBounds(minX, minY, minX + bw, minY + bh);
                    rd.draw(c);
                } else {
                    float artScale = 0.85f;
                    try {
                        String s = cfg().get("iconartscale");
                        if (s != null) {
                            artScale = Float.parseFloat(s.trim());
                        }
                    } catch (Throwable ignored) {
                    }
                    int[] glyph = new int[rw * rh];
                    for (int i = 0; i < rw * rh; i++) {
                        int col = rawPx[i];
                        if ((col >>> 24) <= 200) {
                            continue;
                        }
                        int d = Math.abs(((col >> 16) & 0xff) - pr)
                                + Math.abs(((col >> 8) & 0xff) - pg)
                                + Math.abs((col & 0xff) - pb);
                        if (d > 50) {
                            glyph[i] = col;
                        }
                    }
                    Bitmap glyphBmp = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888);
                    glyphBmp.setPixels(glyph, 0, rw, 0, 0, rw, rh);
                    android.graphics.Paint fill = new android.graphics.Paint();
                    fill.setColor(plate);
                    c.drawRect(minX, minY, minX + bw, minY + bh, fill);
                    float scaleX = (bw / (float) rw) * artScale;
                    float scaleY = (bh / (float) rh) * artScale;
                    float cx = minX + bw / 2f, cy = minY + bh / 2f;
                    android.graphics.RectF dst = new android.graphics.RectF(
                            cx - rw * scaleX / 2f, cy - rh * scaleY / 2f,
                            cx + rw * scaleX / 2f, cy + rh * scaleY / 2f);
                    android.graphics.Paint bp = new android.graphics.Paint(
                            android.graphics.Paint.FILTER_BITMAP_FLAG);
                    c.drawBitmap(glyphBmp, new android.graphics.Rect(0, 0, rw, rh), dst, bp);
                }
            }
            android.graphics.Paint p = new android.graphics.Paint();
            p.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
            c.drawBitmap(vivo, 0, 0, p);
            Class<?> appCls = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            Object app2 = XposedHelpers.callStaticMethod(appCls, "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONREMASK err " + t);
            return null;
        }
    }

    // ================= ����������������€���€��������������������?=================

    /**
     * ���������������������€����������������������� scale �������������������������������?
     * ����� vivo ������?������������������������������������������������������������������€?
     */
    public static class IconPadDrawable extends Drawable {
        private final Drawable src;
        private final Drawable bg;
        private final Drawable fg;
        private final int plate;
        private final float scale;
        private final android.graphics.Paint fillPaint = new android.graphics.Paint();
        private final android.graphics.Rect tmp = new android.graphics.Rect();

        IconPadDrawable(Drawable src, Drawable bg, Drawable fg, int plate, float scale) {
            this.src = src;
            this.bg = bg;
            this.fg = fg;
            this.plate = plate;
            this.scale = scale;
            fillPaint.setColor(plate);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            if (b.isEmpty()) {
                return;
            }
            int insetX = Math.round(b.width() * (1f - scale) / 2f);
            int insetY = Math.round(b.height() * (1f - scale) / 2f);
            if (bg != null && fg != null) {
                bg.setBounds(b);
                bg.draw(canvas);
                tmp.set(b.left + insetX, b.top + insetY, b.right - insetX, b.bottom - insetY);
                fg.setBounds(tmp);
                fg.draw(canvas);
                return;
            }
            if (plate != 0) {
                canvas.drawRect(b, fillPaint);
            }
            tmp.set(b.left + insetX, b.top + insetY, b.right - insetX, b.bottom - insetY);
            src.setBounds(tmp);
            src.draw(canvas);
        }

        @Override
        public void setAlpha(int alpha) {
            src.setAlpha(alpha);
            if (bg != null) bg.setAlpha(alpha);
            if (fg != null) fg.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            src.setColorFilter(colorFilter);
            if (bg != null) bg.setColorFilter(colorFilter);
            if (fg != null) fg.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }

        @Override
        public int getIntrinsicWidth() {
            int w = src.getIntrinsicWidth();
            return w > 0 ? w : (int) (108 * android.content.res.Resources.getSystem().getDisplayMetrics().density);
        }

        @Override
        public int getIntrinsicHeight() {
            int h = src.getIntrinsicHeight();
            return h > 0 ? h : (int) (108 * android.content.res.Resources.getSystem().getDisplayMetrics().density);
        }
    }

    /** 鎶婂師濮嬪浘鏍囧寘鎴愬甫鐣欑櫧鐨?drawable锛涜繑鍥?null 琛ㄧず涓嶅姩瀹?*/
    private static Drawable padIcon(Drawable src, ClassLoader cl) {
        try {
            if (src == null) {
                return null;
            }
            float scale = 0.78f;
            try {
                String s = cfg().get("iconpadscale");
                if (s != null) {
                    scale = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (src instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) src;
                Drawable bg = null, fg = null;
                try {
                    bg = ai.getBackground();
                    fg = ai.getForeground();
                } catch (Throwable ignored) {
                }
                if (bg == null || fg == null) {
                    return null;
                }
                return new IconPadDrawable(src, bg, fg, 0, scale);
            }
            if (!(src instanceof android.graphics.drawable.BitmapDrawable)) {
                return null; // ��������������������������?vivo �������������
            }
            Bitmap probe = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
            Canvas pc = new Canvas(probe);
            src.setBounds(0, 0, 96, 96);
            src.draw(pc);
            int[] px = new int[96 * 96];
            probe.getPixels(px, 0, 96, 0, 0, 96, 96);
            int plate = cornerColor(px, 96, 96);
            if (plate == 0) {
                plate = 0;
            }
            return new IconPadDrawable(src, null, null, plate, scale);
        } catch (Throwable t) {
            log("ICONPAD err " + t);
            return null;
        }
    }

    /** 鍥涜 8x8 鍖哄煙鐨勫钩鍧囪壊锛涘洓瑙掗兘涓嶉€忔槑涓旈鑹叉帴杩戞墠杩斿洖锛屽惁鍒?0 */
    private static int cornerColor(int[] px, int w, int h) {
        int[][] corners = {{0, 0}, {w - 8, 0}, {0, h - 8}, {w - 8, h - 8}};
        int[] cols = new int[corners.length];
        for (int i = 0; i < corners.length; i++) {
            int sr = 0, sg = 0, sb = 0, n = 0;
            for (int y = corners[i][1]; y < corners[i][1] + 8; y++) {
                for (int x = corners[i][0]; x < corners[i][0] + 8; x++) {
                    if (x < 0 || y < 0 || x >= w || y >= h) {
                        continue;
                    }
                    int c = px[y * w + x];
                    if ((c >>> 24) < 240) {
                        continue;
                    }
                    sr += (c >> 16) & 0xff;
                    sg += (c >> 8) & 0xff;
                    sb += c & 0xff;
                    n++;
                }
            }
            if (n < 32) {
                return 0;
            }
            cols[i] = 0xff000000 | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
        }
        int r0 = (cols[0] >> 16) & 0xff, g0 = (cols[0] >> 8) & 0xff, b0 = cols[0] & 0xff;
        for (int i = 1; i < cols.length; i++) {
            int d = Math.abs(((cols[i] >> 16) & 0xff) - r0)
                    + Math.abs(((cols[i] >> 8) & 0xff) - g0)
                    + Math.abs((cols[i] & 0xff) - b0);
            if (d > 30) {
                return 0;
            }
        }
        return cols[0];
    }

    private static final Map<String, String> ICON_PROBE_DONE = new HashMap<>();

    /** �������������������������������?/ �������������������������"����������"������?*/
    private static void probeAppIcon(Object iconView, ClassLoader cl) {
        try {
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            String title = iconTitle(iconView);
            if (ICON_PROBE_DONE.containsKey(pkg)) {
                return;
            }
            Object app = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Object pm = XposedHelpers.callMethod(app, "getPackageManager");
            Drawable d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
            String s;
            if (d instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) d;
                float fg = ratio(ai.getForeground());
                float bg = ratio(ai.getBackground());
                s = "adaptive fgRatio=" + String.format(Locale.US, "%.3f", fg)
                        + " bgRatio=" + String.format(Locale.US, "%.3f", bg);
            } else {
                s = d.getClass().getName() + " ratio=" + String.format(Locale.US, "%.3f", ratio(d));
            }
            ICON_PROBE_DONE.put(pkg, s);
            log("ICONPROBE " + title + " " + pkg + " " + s);
        } catch (Throwable t) {
            log("ICONPROBE err " + t);
        }
    }

    /** 缁樺埗鍒?240x240 鍚庯紝鍐呭 bbox 瀹藉害 / 240 */
    private static float ratio(Drawable d) {
        try {
            if (d == null) {
                return -1f;
            }
            Bitmap bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, 240, 240);
            d.draw(c);
            return contentRatio(bmp);
        } catch (Throwable t) {
            return -2f;
        }
    }

    private static float contentRatio(Bitmap bmp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        int minX = w, maxX = -1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                if ((px[row + x] >>> 24) > 10) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                }
            }
        }
        if (maxX < 0) {
            return 0f;
        }
        return (maxX - minX + 1) / (float) w;
    }

    /**
     * ����������"�������������"����������
     * vivo 姝ｅ父鍥炬爣鍦?240 鐢诲竷閲屽唴瀹圭害 180锛?.75 鍐呰竟璺濓級锛岀缉鍒版牸瀛愰噷鍚庣害 142/198銆?
            // 鍙鐞?鑰佸紡鏁村潡浣嶅浘 + 鍥涜鍚岃壊"鐨勫浘鏍囷紙QQ 杩欑被锛夛紝鍏跺畠涓€寰嬩笉鍔?
     * 杩欓噷妫€娴嬪唴瀹?bbox 鍗犳瘮 >= min 鏃讹紝鎶婂唴瀹规寜 scale 缂╁皬骞跺眳涓噸鐢伙紙淇濇寔鐢诲竷灏哄/浣嶇疆涓嶅彉锛夈€?
     */
    private static Object normalizeCellDrawable(Object drawable, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cw = maxX - minX + 1;
            int ch = maxY - minY + 1;
            float minRatio = 0.90f;
            try {
                String s = cfg().get("iconnormmin");
                if (s != null) {
                    minRatio = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (cw < minRatio * w) {
                return null;
            }
            float scale = 0.78f;
            try {
                String s = cfg().get("iconnormscale");
                if (s != null) {
                    scale = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            int nw = Math.round(cw * scale);
            int nh = Math.round(ch * scale);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            android.graphics.Rect srcR = new android.graphics.Rect(minX, minY, maxX + 1, maxY + 1);
            int left = minX + (cw - nw) / 2;
            int top = minY + (ch - nh) / 2;
            android.graphics.Rect dstR = new android.graphics.Rect(left, top, left + nw, top + nh);
            c.drawBitmap(src, srcR, dstR, paint);
            Class<?> appCls = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            Object app = XposedHelpers.callStaticMethod(appCls, "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONNORM normalize err " + t);
            return null;
        }
    }

    /** 鎶?drawable 鐢绘垚 target x target 鐨勪綅鍥撅紝鍐嶅寘鎴?launcher 鐨?n7.g0 */
    private static Object rescaleDrawable(Object drawable, int target, ClassLoader cl) {
        try {
            Drawable d = (Drawable) drawable;
            int iw = d.getIntrinsicWidth();
            int ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0) {
                return null;
            }
            Bitmap src = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(src);
            d.setBounds(0, 0, iw, ih);
            d.draw(c);
            Bitmap out = Bitmap.createScaledBitmap(src, target, target, true);
            Class<?> appCls = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            Object app = XposedHelpers.callStaticMethod(appCls, "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, target, target);
            return nd;
        } catch (Throwable t) {
            log("ICONFIX rescale err " + t);
            return null;
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger STACK_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 鎶?drawable 鐢绘垚 PNG 瀛樺埌 launcher 绉佹湁 files/iconshots/ 涓嬶紝渚夸簬绂荤嚎瀵规瘮 */
    private static void saveDrawable(Drawable d, String name) {
        try {
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            File dir = new File("/data/user_de/0/com.bbk.launcher2/files/iconshots");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String safe = name.replaceAll("[^0-9A-Za-z\\u4e00-\\u9fa5._-]", "_");
            File f = new File(dir, safe + ".png");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
        } catch (Throwable t) {
            log("ICONSAVE err " + name + " " + t);
        }
    }

    private static void saveBitmap(Bitmap bmp, String name) {
        try {
            File dir = new File("/data/user_de/0/com.bbk.launcher2/files/iconshots");
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String safe = name.replaceAll("[^0-9A-Za-z\\u4e00-\\u9fa5._-]", "_");
            File f = new File(dir, safe + ".png");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
        } catch (Throwable t) {
            log("ICONSAVE2 err " + name + " " + t);
        }
    }

    /**
     * ����������cfg iconround=1��������������� vivo �����������?
     *   璇诲彇 PackageManager 閲岀殑鍘熷搴旂敤鍥炬爣 鈫?鍐呭缂╁埌 iconroundinner 鈫?鏀捐繘 iconroundradius 鍦嗚鐭╁舰
     *   �?������������������������������������������������/���������������������������������€?
     * 鍙€?iconroundmask=1 鏃跺啀濂?vivo 鐨?alpha 钂欑増锛屼繚璇佷笌妗岄潰椋庢牸瀹屽叏涓€鑷淬€?
     */
    private static void drawEdgeExtend(Canvas c, Bitmap content, int x0, int y0, int nw, int nh, int s) {
        android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
        // ��������������������������������������������������������/���������������������€����������
        int k = Math.max(1, Math.min(nw, nh) / 12);
        int lx = Math.min(k, nw - 1), rx = Math.max(0, nw - 1 - k);
        int ty = Math.min(k, nh - 1), by = Math.max(0, nh - 1 - k);
        if (x0 > 0) {
            c.drawBitmap(content, new Rect(lx, 0, lx + 1, nh), new Rect(0, y0, x0, y0 + nh), p);
            c.drawBitmap(content, new Rect(rx, 0, rx + 1, nh), new Rect(x0 + nw, y0, s, y0 + nh), p);
            c.drawBitmap(content, new Rect(lx, ty, lx + 1, ty + 1), new Rect(0, 0, x0, y0), p);
            c.drawBitmap(content, new Rect(rx, ty, rx + 1, ty + 1), new Rect(x0 + nw, 0, s, y0), p);
            c.drawBitmap(content, new Rect(lx, by, lx + 1, by + 1), new Rect(0, y0 + nh, x0, s), p);
            c.drawBitmap(content, new Rect(rx, by, rx + 1, by + 1), new Rect(x0 + nw, y0 + nh, s, s), p);
        }
        if (y0 > 0) {
            c.drawBitmap(content, new Rect(0, ty, nw, ty + 1), new Rect(x0, 0, x0 + nw, y0), p);
            c.drawBitmap(content, new Rect(0, by, nw, by + 1), new Rect(x0, y0 + nh, x0 + nw, s), p);
        }
    }

    /** ��� bbox �€������������������������������������?�����/�������������€�����?*/
    private static int boundaryColor(int[] px, int w, int h, int minX, int minY, int maxX, int maxY) {
        int sr = 0, sg = 0, sb = 0, n = 0;
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                if (x != minX && x != maxX && y != minY && y != maxY) {
                    continue;
                }
                if (x < 0 || y < 0 || x >= w || y >= h) {
                    continue;
                }
                int c = px[y * w + x];
                if ((c >>> 24) < 200) {
                    continue;
                }
                sr += (c >> 16) & 0xff;
                sg += (c >> 8) & 0xff;
                sb += c & 0xff;
                n++;
            }
        }
        if (n < 8) {
            return 0;
        }
        return 0xff000000 | ((sr / n) << 16) | ((sg / n) << 8) | (sb / n);
    }

    /**
     * iconrect=1锛氫笉璧?vivo 閲嶇粯閾捐矾銆?
     *   鑷€傚簲鍥炬爣鎷?bg/fg 鐢绘垚鐭╁舰锛堢粫杩囩郴缁熻挋鐗堬級鈫?缁熶竴缂╁埌 iconrectinner 鈫?鑷繁鍒囧渾瑙掔煩褰€?
     *   ��������€���������������?������?�?������?����?
     */
    /**
     * iconvivo=1：直接拿 vivo 已渲染好的位图（颜色/矢量一定正确），只做两件事：
     *   1) 统一缩放到固定尺寸（iconvivosize × 格子宽），不管原内容多大；
     *   2) 切统一圆角（iconvivosradius）。
     * 不读 PM 图标、不取色、不延展 —— 不会再出现黑块。
     */
    /**
     * iconwhite=1: white rounded-rect plate + vivo bitmap on top.
     * The plate fills the transparent corners, so circular/rounded icons get the same outer shape.
     */
    private static float meanLum(Bitmap b) {
        try {
            int w = b.getWidth(), h = b.getHeight();
            int[] px = new int[w * h];
            b.getPixels(px, 0, w, 0, 0, w, h);
            long s = 0;
            int n = 0;
            for (int i = 0; i < px.length; i += 7) {
                int c = px[i];
                if ((c >>> 24) > 40) {
                    s += ((c >> 16) & 0xff) * 3L + ((c >> 8) & 0xff) * 4L + (c & 0xff);
                    n++;
                }
            }
            return n > 0 ? (s / (float) n / 8f / 255f) : 0f;
        } catch (Throwable t) {
            return 0f;
        }
    }

    /**
     * iconsmart=1: split by icon type.
     *  - adaptive icon: rebuild from foreground layer (unmasked rectangle) -> our rounded rect
     *  - plain bitmap icon: keep its own shape, only normalize size
     */
    private static volatile int styleCacheRadius = -1;
    private static volatile long styleCacheAt = 0;

    /** 0 = 开放(radius 0 or style 4), 1 = 中等(radius 1), 2 = 圆润(radius 2) */
    private static int launcherStyleMode(ClassLoader cl) {
        long now = System.currentTimeMillis();
        if (styleCacheRadius >= 0 && now - styleCacheAt < 2000) {
            return styleCacheRadius;
        }
        int v = 0;
        try {
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Object ctx = XposedHelpers.callMethod(app, "getApplicationContext");
            Object cr = XposedHelpers.callMethod(ctx, "getContentResolver");
            Object se = XposedHelpers.callStaticMethod(android.provider.Settings.Global.class,
                    "getInt", cr, "theme_icons_style_explore", 4);
            Object rs = XposedHelpers.callStaticMethod(android.provider.Settings.Global.class,
                    "getInt", cr, "explore_launcher_icons_radius_style", 0);
            int style = ((Number) se).intValue();
            int radius = ((Number) rs).intValue();
            if (style == 4 || radius == 0) {
                v = 0;
            } else if (radius >= 2) {
                v = 2;
            } else {
                v = 1;
            }
        } catch (Throwable t) {
            v = 0;
        }
        styleCacheRadius = v;
        styleCacheAt = now;
        return v;
    }

    // ===== ����ͼ��������������һ����������ֱ����������ʸ��λͼ =====
    private static final String SET_ICON_PATH =
            "/data/user_de/0/com.bbk.launcher2/files/settings_icon.png";
    /** ���������������������launcher files ��������������������������?*/
    private static final String SET_ICON_PRESET_PATH =
            "/system/etc/tb710extras/cfg/settings_icon.png";
    private static final String THEME_DESC_PATH = "/data/bbkcore/theme/description.xml";

    /** mode 1 �������������������� path|size|mtime ���������������������€?*/
    private static volatile Bitmap fixedArt = null;
    private static volatile String fixedArtKey = "";
    /** ��������������������������������������������������������?*/
    private static volatile boolean fixedMissingLogged = false;
    /** seticonlog ����������������€ key 3 ���������€���€?*/
    private static volatile String setLogKey = "";
    private static volatile long setLogAt = 0L;

    private static void setIconLog(String msg) {
        if (cfgInt("seticonlog", 0) != 1) {
            return;
        }
        long now = System.currentTimeMillis();
        if (msg.equals(setLogKey) && now - setLogAt < 3000) {
            return;
        }
        setLogKey = msg;
        setLogAt = now;
        log("ICONSET " + msg);
    }

    /** seticonmode�?=����� 1=��������������?2=�����������?*/
    private static int setIconMode() {
        return cfgInt("seticonmode", 1);
    }

    private static Object launcherAppCtx(ClassLoader cl) {
        Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
        return XposedHelpers.callMethod(app, "getApplicationContext");
    }

    /** �?settings.<ns>.<key>��ns: "system" / "global"��������������� ""�?*/
    private static String settingsString(String ns, String key, ClassLoader cl) {
        try {
            Object cr = XposedHelpers.callMethod(launcherAppCtx(cl), "getContentResolver");
            Class<?> cls = "global".equals(ns)
                    ? android.provider.Settings.Global.class
                    : android.provider.Settings.System.class;
            Object v = XposedHelpers.callStaticMethod(cls, "getString", cr, key);
            return v == null ? "" : String.valueOf(v).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean idInList(String id, String csv) {
        if (id == null || id.isEmpty() || csv == null || csv.isEmpty()) {
            return false;
        }
        for (String s : csv.split(",")) {
            if (id.equals(s.trim())) {
                return true;
            }
        }
        return false;
    }

    /**
     * ������������������������������?������?���������������������������
     * 1) /data/bbkcore/theme/description.xml ������?     * 2) settings/system/theme_id ����� seticondefid ����������������?17107751,1141�����
     * 3) ���������������� com.android.settings.png
     *    �?data/bbkcore/download/style/&lt;N&gt;/icons�?data/bbkcore/theme/icons���€?     * �������������������������������������� null�?     */
    private static String themeGate(ClassLoader cl) {
        try {
            if (new File(THEME_DESC_PATH).exists()) {
                return "desc=" + THEME_DESC_PATH;
            }
        } catch (Throwable ignored) {
        }
        try {
            String id = settingsString("system", "theme_id", cl);
            if (!id.isEmpty()) {
                String allow = cfgStr("seticondefid", "17107751,1141");
                if (!idInList(id, allow)) {
                    return "theme_id=" + id;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            int n = 4;
            try {
                n = Integer.parseInt(settingsString("global", "theme_icons_style_explore", cl));
            } catch (Throwable ignored) {
            }
            String[] dirs = {
                    "/data/bbkcore/download/style/" + n + "/icons",
                    "/data/bbkcore/theme/icons"};
            for (String d : dirs) {
                File f = new File(d, "com.android.settings.png");
                if (f.exists()) {
                    return "themedicon=" + f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** ���������������seticonfixed &gt; launcher files ������?&gt; ���������������������������� null�?*/
    private static String fixedIconPath() {
        String custom = cfgStr("seticonfixed", "");
        if (custom != null && !custom.isEmpty()) {
            if (new File(custom).exists()) {
                return custom;
            }
            log("ICONSET fixed miss seticonfixed=" + custom);
        }
        if (new File(SET_ICON_PATH).exists()) {
            return SET_ICON_PATH;
        }
        if (new File(SET_ICON_PRESET_PATH).exists()) {
            return SET_ICON_PRESET_PATH;
        }
        return null;
    }

    private static Bitmap fixedSettingsIcon() {
        try {
            String p = fixedIconPath();
            if (p == null) {
                return null;
            }
            File f = new File(p);
            String key = p + "|" + f.length() + "|" + f.lastModified();
            Bitmap cur = fixedArt;
            if (cur != null && !cur.isRecycled() && key.equals(fixedArtKey)) {
                return cur;
            }
            Bitmap b = android.graphics.BitmapFactory.decodeFile(p);
            if (b == null) {
                setIconLog("fixed decode failed " + p);
                return null;
            }
            fixedArt = b;
            fixedArtKey = key;
            setIconLog("fixed load " + p + " " + b.getWidth() + "x" + b.getHeight());
            return b;
        } catch (Throwable t) {
            log("ICONSET fixed err " + t);
            return null;
        }
    }

    /**
     * ����€����������€�������ItemIcon.E6 / MorphItemIcon.m9 ��������€?     * ����� null �?�������������������������������?Drawable �?�����������?     */
    private static Object settingsIconFix(Object drawable, ClassLoader cl, String where) {
        try {
            int mode = setIconMode();
            if (mode == 0) {
                setIconLog("skip mode0 @" + where);
                return null;
            }
            int styleMode = launcherStyleMode(cl);
            String gate = themeGate(cl);
            if (gate != null) {
                setIconLog("skip theme(" + gate + ") mode=" + mode
                        + " style=" + styleMode + " @" + where);
                return null;
            }
            if (mode == 1) {
                Bitmap art = fixedSettingsIcon();
                if (art == null) {
                    // �����������������������€€����� mode 0����������������������€�?
                    if (!fixedMissingLogged) {
                        fixedMissingLogged = true;
                        log("ICONSET fixed missing (tried " + SET_ICON_PATH + " , "
                                + SET_ICON_PRESET_PATH + ") -> degrade to mode0");
                    }
                    return null;
                }
                Object rep = replayWithArt(drawable, cl, styleMode, art);
                setIconLog("fixed style=" + styleMode + " art=" + art.getWidth() + "x"
                        + art.getHeight() + " rep=" + (rep != null) + " @" + where);
                return rep;
            }
            // mode 2�����������������������������������������?
            if (styleMode == 0) {
                captureSettingsIcon(drawable);
                setIconLog("capture style=0 @" + where);
                if (cfgInt("iconnorm", 0) == 1) {
                    return normalizeCellDrawable(drawable, cl);
                }
                return null;
            }
            Object rep = replaySettingsIcon(drawable, cl, styleMode);
            if (rep != null) {
                setIconLog("replay style=" + styleMode + " @" + where);
                return rep;
            }
            Object si = settingsIcon(drawable, cl, 0.78f);
            if (si != null) {
                return si;
            }
            return normalizeCellDrawable(drawable, cl);
        } catch (Throwable t) {
            log("ICONSET entry err " + t);
            return null;
        }
    }

    private static void captureSettingsIcon(Object drawable) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return;
            }
            Bitmap b = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (b == null || b.isRecycled()) {
                return;
            }
            // ��������������ȡ���� bbox ����������������������ʱ����������
            int bw = b.getWidth(), bh = b.getHeight();
            int[] px = new int[bw * bh];
            b.getPixels(px, 0, bw, 0, 0, bw, bh);
            int minX = bw, minY = bh, maxX = -1, maxY = -1;
            for (int y = 0; y < bh; y++) {
                int row = y * bw;
                for (int x = 0; x < bw; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return;
            }
            int side = Math.min(maxX - minX + 1, maxY - minY + 1);
            int cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
            int lx = Math.max(0, cx - side / 2), ly = Math.max(0, cy - side / 2);
            if (lx + side > bw) lx = bw - side;
            if (ly + side > bh) ly = bh - side;
            Bitmap sq = Bitmap.createBitmap(b, lx, ly, side, side);
            File f = new File(SET_ICON_PATH);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            sq.compress(Bitmap.CompressFormat.PNG, 100, fos);
            fos.close();
            log("ICONSET capture " + sq.getWidth() + "x" + sq.getHeight());
        } catch (Throwable t) {
            log("ICONSET capture err " + t);
        }
    }

    private static Bitmap loadSettingsIcon() {
        try {
            File f = new File(SET_ICON_PATH);
            if (!f.exists()) {
                return null;
            }
            return android.graphics.BitmapFactory.decodeFile(SET_ICON_PATH);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 用采集到的设置图标替换：等比缩到 0.707 格子，圆角按风格（圆润=圆） */
    private static Object replaySettingsIcon(Object drawable, ClassLoader cl, int styleMode) {
        return replayWithArt(drawable, cl, styleMode, loadSettingsIcon());
    }

    /** ������?art �����������?.707 ����� + �����������������������������������������€������?*/
    private static Object replayWithArt(Object drawable, ClassLoader cl, int styleMode, Bitmap art) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap cell = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (cell == null || art == null) {
                return null;
            }
            int w = cell.getWidth(), h = cell.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            int[] px = new int[w * h];
            cell.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int box = Math.max(16, Math.round(Math.min(w, h) * cfgSetIconScale()));
            int bx = (minX + maxX) / 2 - box / 2, by = (minY + maxY) / 2 - box / 2;
            float radius = styleMode == 2 ? 0.5f : 0.22f;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Path path = new android.graphics.Path();
            float rr = radius * box;
            path.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(path);
            oc.drawBitmap(art, new Rect(0, 0, art.getWidth(), art.getHeight()),
                    new Rect(bx, by, bx + box, by + box),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            oc.restoreToCount(sc);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONSET replay err " + t);
            return null;
        }
    }


    /**
     * 「设置」专用：底板保持原尺寸，只把齿轮缩到 art 倍。
     * 做法：取 vivo 图里底板色（内容 bbox 上部内缩处采样）铺满圆角底板，再把齿轮缩到 art 居中叠上。
     */
    private static Object settingsIcon(Object drawable, ClassLoader cl, float art) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cw = maxX - minX + 1, ch = maxY - minY + 1;
            // 底板色：内容上部 8% 处、水平居中的像素（那里是底板，不是齿轮）
            int sx = (minX + maxX) / 2;
            int sy = minY + Math.max(1, ch / 12);
            int plate = px[sy * w + sx];
            if ((plate >>> 24) < 200) {
                plate = px[(minY + ch / 2) * w + minX + 1];
            }
            if ((plate >>> 24) < 200) {
                return null;
            }
            plate = plate | 0xFF000000;
            float radius = 0.22f;
            int nw = Math.round(cw * art), nh = Math.round(ch * art);
            int left = minX + (cw - nw) / 2, top = minY + (ch - nh) / 2;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Path path = new android.graphics.Path();
            float rr = radius * Math.min(cw, ch);
            path.addRoundRect(new android.graphics.RectF(minX, minY, minX + cw, minY + ch),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(path);
            android.graphics.Paint fill = new android.graphics.Paint();
            fill.setColor(plate);
            oc.drawRect(minX, minY, minX + cw, minY + ch, fill);
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            oc.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1),
                    new Rect(left, top, left + nw, top + nh), bp);
            oc.restoreToCount(sc);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONSET err " + t);
            return null;
        }
    }

    /** 强制把内容按 scale 缩小并居中（不设 90% 阈值），用于"设置"这类 vivo 重绘偏大的图标 */
    private static Object shrinkContentForce(Object drawable, float scale, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cw = maxX - minX + 1, ch = maxY - minY + 1;
            if (cw < w * 0.30f) {
                return null;
            }
            int nw = Math.round(cw * scale), nh = Math.round(ch * scale);
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            int left = minX + (cw - nw) / 2;
            int top = minY + (ch - nh) / 2;
            c.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1),
                    new Rect(left, top, left + nw, top + nh), paint);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONSHRINK err " + t);
            return null;
        }
    }

    private static Object smartIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof Drawable)) {
                return null;
            }
            boolean inputNotBitmap = !(drawable instanceof android.graphics.drawable.BitmapDrawable);
            Bitmap vivo;
            if (!inputNotBitmap) {
                vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            } else {
                // Dock/ʸ������λͼ��������������������Ⱦ��λͼ������ͳһ����
                Drawable dd = (Drawable) drawable;
                int iw = Math.max(64, dd.getIntrinsicWidth());
                int ih = Math.max(64, dd.getIntrinsicHeight());
                vivo = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888);
                Canvas c0 = new Canvas(vivo);
                dd.setBounds(0, 0, iw, ih);
                dd.draw(c0);
            }
            if (vivo == null || vivo.isRecycled()) {
                return null;
            }
            int w = vivo.getWidth(), h = vivo.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            if (pkg == null || pkg.isEmpty() || "null".equals(pkg)) {
                // Dock ������������������������"��������С"������������������������
                return normalizeCellDrawable(drawable, cl);
            }
            int styleMode = launcherStyleMode(cl);
            if ("com.android.settings".equals(pkg)) {
                // settings icon: single entry (seticonmode 0/1/2 + third-party-theme gate + fixed art)
                return settingsIconFix(drawable, cl, "E6");
            }
            if (styleMode == 0) {
                return normalizeCellDrawable(drawable, cl);
            }
            Object raw = RAW_ICON_CACHE.get("smart:" + pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                Drawable d = null;
                try {
                    Object ctx = XposedHelpers.callMethod(app, "getApplicationContext");
                    Object la = XposedHelpers.callMethod(ctx, "getSystemService", "launcherapps");
                    Object user = XposedHelpers.callStaticMethod(android.os.Process.class, "myUserHandle");
                    java.util.List<?> list = (java.util.List<?>) XposedHelpers.callMethod(
                            la, "getActivityList", pkg, user);
                    if (list != null && !list.isEmpty()) {
                        Resources lres = (Resources) XposedHelpers.callMethod(app, "getResources");
                        d = (Drawable) XposedHelpers.callMethod(list.get(0), "getIcon",
                                lres.getDisplayMetrics().densityDpi);
                    }
                } catch (Throwable ignored) {
                }
                if (d == null) {
                    d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                }
                raw = (d == null) ? Boolean.FALSE : d;
                RAW_ICON_CACHE.put("smart:" + pkg, raw);
            }
            if (!(raw instanceof Drawable)) {
                return null;
            }
            Drawable rd = (Drawable) raw;

            float sizeF = 0.707f, radius = 0.22f;
            try {
                String s = cfg().get("iconsmartsize");
                if (s != null && !s.trim().isEmpty()) {
                    sizeF = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconsmartradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (sizeF < 0.4f || sizeF > 1f) {
                sizeF = 0.707f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }
            if (styleMode == 2) {
                radius = 0.5f;   // 圆润：全部裁成圆形
            }

            int side = Math.min(w, h);
            boolean forceVivo = inputNotBitmap || pkg.startsWith("com.bbk.")
                    || pkg.equals("com.android.BBKClock")
                    || pkg.equals("com.android.bbk.lockscreen3");
            Bitmap source = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas srcC = new Canvas(source);
            if (rd instanceof android.graphics.drawable.AdaptiveIconDrawable && !forceVivo) {
                // adaptive: draw directly (correct colors); system mask shape is uniform for this class
                rd.setBounds(0, 0, side, side);
                rd.draw(srcC);
            } else if (rd instanceof android.graphics.drawable.VectorDrawable || forceVivo) {
                // ʸ��ͼ������������������ɫ�������������� vivo ����Ⱦ��λͼ
                int[] vp = new int[w * h];
                vivo.getPixels(vp, 0, w, 0, 0, w, h);
                int minX = w, minY = h, maxX = -1, maxY = -1;
                for (int y = 0; y < h; y++) {
                    int row = y * w;
                    for (int x = 0; x < w; x++) {
                        if ((vp[row + x] >>> 24) > 10) {
                            if (x < minX) minX = x;
                            if (x > maxX) maxX = x;
                            if (y < minY) minY = y;
                            if (y > maxY) maxY = y;
                        }
                    }
                }
                if (maxX < 0) {
                    return null;
                }
                srcC.drawBitmap(vivo, new Rect(minX, minY, maxX + 1, maxY + 1),
                        new Rect(0, 0, side, side),
                        new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            } else {
                // legacy bitmap: use the APP ICON ITSELF (not the launcher-masked vivo bitmap)
                int iw = rd.getIntrinsicWidth(), ih = rd.getIntrinsicHeight();
                if (iw <= 0 || ih <= 0) {
                    iw = side;
                    ih = side;
                }
                Bitmap tmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                Canvas tc = new Canvas(tmp);
                float k = Math.min(side / (float) iw, side / (float) ih);
                int dw = Math.max(1, Math.round(iw * k)), dh = Math.max(1, Math.round(ih * k));
                tc.save();
                tc.translate((side - dw) / 2f, (side - dh) / 2f);
                rd.setBounds(0, 0, dw, dh);
                rd.draw(tc);
                tc.restore();
                // ���� bbox ��������֤��ͼ������ռ��һ��
                int[] tp = new int[side * side];
                tmp.getPixels(tp, 0, side, 0, 0, side, side);
                int tMinX = side, tMinY = side, tMaxX = -1, tMaxY = -1;
                for (int y = 0; y < side; y++) {
                    int row = y * side;
                    for (int x = 0; x < side; x++) {
                        if ((tp[row + x] >>> 24) > 10) {
                            if (x < tMinX) tMinX = x;
                            if (x > tMaxX) tMaxX = x;
                            if (y < tMinY) tMinY = y;
                            if (y > tMaxY) tMaxY = y;
                        }
                    }
                }
                if (tMaxX > 0 && tMaxY > 0) {
                    srcC.drawBitmap(tmp, new Rect(tMinX, tMinY, tMaxX + 1, tMaxY + 1),
                            new Rect(0, 0, side, side),
                            new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
                } else {
                    srcC.drawBitmap(tmp, 0, 0, null);
                }
            }

            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            int box = Math.max(16, Math.round(side * sizeF));
            // λ������ vivo ԭ����������������������������ѹ��������Ӧ������
            int[] vpx = new int[w * h];
            vivo.getPixels(vpx, 0, w, 0, 0, w, h);
            int vMinX = w, vMinY = h, vMaxX = -1, vMaxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((vpx[row + x] >>> 24) > 10) {
                        if (x < vMinX) vMinX = x;
                        if (x > vMaxX) vMaxX = x;
                        if (y < vMinY) vMinY = y;
                        if (y > vMaxY) vMaxY = y;
                    }
                }
            }
            if (vMaxX < 0) {
                return null;
            }
            int cx0 = (vMinX + vMaxX) / 2, cy0 = (vMinY + vMaxY) / 2;
            int bx = cx0 - box / 2, by = cy0 - box / 2;
            android.graphics.Path p = new android.graphics.Path();
            float rr = radius * box;
            p.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(p);
            // art = 内容占绘制框的比例，默认 1.0（与历史行为一致）。
            // 注意：小于 1 会把 source 自己的圆角/描边露在裁剪框里（圆润档会从圆变成八边形），
            // 只有在确实需要给满版 art 留内边距时才用 cfg iconsmartart 调小（0.60~1.00）。
            float art = 1.0f;
            try {
                String s = cfg().get("iconsmartart");
                if (s != null && !s.trim().isEmpty()) {
                    art = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (art < 0.6f || art > 1f) {
                art = 1.0f;
            }
            int asz = Math.max(8, Math.round(box * art));
            int ax = bx + (box - asz) / 2, ay = by + (box - asz) / 2;
            oc.drawBitmap(source, new Rect(0, 0, side, side),
                    new Rect(ax, ay, ax + asz, ay + asz),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            oc.restoreToCount(sc);

            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(out, "smart_out_" + iconTitle(iconView));
            }
            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONSMART err " + t);
            return null;
        }
    }

    private static Object whitePlateIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            float sizeF = 0.707f, radius = 0.22f, art = 1.0f;
            try {
                String s = cfg().get("iconwhitesize");
                if (s != null && !s.trim().isEmpty()) {
                    sizeF = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconwhiteradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconwhiteart");
                if (s != null && !s.trim().isEmpty()) {
                    art = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (sizeF < 0.4f || sizeF > 1f) {
                sizeF = 0.707f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }
            if (art <= 0.2f || art > 1f) {
                art = 1.0f;
            }

            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;

            int box = Math.max(16, Math.round(Math.min(w, h) * sizeF));
            int bx = cx - box / 2, by = cy - box / 2;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Path p = new android.graphics.Path();
            float rr = radius * box;
            p.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(p);
            android.graphics.Paint wp = new android.graphics.Paint();
            wp.setColor(android.graphics.Color.rgb(247,247,247));
            wp.setStyle(android.graphics.Paint.Style.FILL);
            oc.drawRect(bx, by, bx + box, by + box, wp);
            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(src, "white_src_" + iconTitle(iconView));
            }
            int asz = Math.max(1, Math.round(box * art));
            int ax = bx + (box - asz) / 2, ay = by + (box - asz) / 2;
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            oc.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1),
                    new Rect(ax, ay, ax + asz, ay + asz), bp);
            oc.restoreToCount(sc);

            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(out, "white_out_" + iconTitle(iconView));
            }
            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONWHITE err " + t);
            return null;
        }
    }

    private static Object vivoIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap src = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            float sizeF = 0.707f, radius = 0.22f;
            try {
                String s = cfg().get("iconvivosize");
                if (s != null && !s.trim().isEmpty()) {
                    sizeF = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconvivosradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (sizeF < 0.4f || sizeF > 1f) {
                sizeF = 0.707f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }

            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;

            int box = Math.max(16, Math.round(Math.min(w, h) * sizeF));
            int bx = cx - box / 2, by = cy - box / 2;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Path p = new android.graphics.Path();
            float rr = radius * box;
            p.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(p);
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            oc.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1),
                    new Rect(bx, by, bx + box, by + box), bp);
            oc.restoreToCount(sc);

            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(out, "vivo_out_" + iconTitle(iconView));
            }
            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONVIVO err " + t);
            return null;
        }
    }

    private static Object rectIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (vivo == null || vivo.isRecycled()) {
                return null;
            }
            int w = vivo.getWidth(), h = vivo.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg;
            try {
                pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            } catch (Throwable t) {
                return null;
            }
            if (pkg == null || pkg.isEmpty() || "null".equals(pkg)) {
                return null;
            }
            String only = cfg().get("iconrectpkgs");
            if (only != null && !only.trim().isEmpty() && !isPkgIn(only, pkg)) {
                return null;
            }
            Object raw = RAW_ICON_CACHE.get(pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                // �����������?Activity ����������vivo ��������������������SplashLightIcon ������?
                // getApplicationIcon 鍦ㄩ儴鍒?App 涓婅繑鍥炵殑鏄繁鑹?鍗曡壊鍙樹綋
                Drawable d = null;
                // ����������LauncherApps.getActivityList().getIcon() ���€?�������������������?
                try {
                    Object ctx = XposedHelpers.callMethod(app, "getApplicationContext");
                    Object la = XposedHelpers.callMethod(ctx, "getSystemService", "launcherapps");
                    Object user = XposedHelpers.callStaticMethod(android.os.Process.class, "myUserHandle");
                    java.util.List<?> list = (java.util.List<?>) XposedHelpers.callMethod(
                            la, "getActivityList", pkg, user);
                    if (list != null && !list.isEmpty()) {
                        Object lai = list.get(0);
                        Resources lres = (Resources) XposedHelpers.callMethod(app, "getResources");
                        int dens = lres.getDisplayMetrics().densityDpi;
                        d = (Drawable) XposedHelpers.callMethod(lai, "getIcon", dens);
                        if (cfgInt("iconlog", 1) != 0) {
                            log("ICONRECT src " + pkg + " launcherapps"
                                    + (d == null ? "" : " " + d.getClass().getName()));
                        }
                    }
                } catch (Throwable ignored) {
                }
                // 绗簩浼樺厛锛氬惎鍔?Activity 鐨勫浘鏍囷紙vivo 涔熸槸鎸?splash 鍥炬爣璧扮殑锛?
                if (d == null) {
                    try {
                        Intent li = (Intent) XposedHelpers.callMethod(pm, "getLaunchIntentForPackage", pkg);
                        if (li != null) {
                            ComponentName cn = li.getComponent();
                            if (cn != null) {
                                d = (Drawable) XposedHelpers.callMethod(pm, "getActivityIcon", cn);
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONRECT src " + pkg + " act=" + cn.flattenToShortString());
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (d == null) {
                    d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                    if (cfgInt("iconlog", 1) != 0) {
                        log("ICONRECT src " + pkg + " app=1");
                    }
                }
                raw = (d == null) ? Boolean.FALSE : d;
                RAW_ICON_CACHE.put(pkg, raw);
            }
            if (!(raw instanceof Drawable)) {
                return null;
            }
            Drawable rd = (Drawable) raw;

            if (cfgInt("iconlog", 1) != 0) {
                log("ICONRECT cls " + pkg + " " + rd.getClass().getName()
                        + " intr=" + rd.getIntrinsicWidth() + "x" + rd.getIntrinsicHeight());
            }
            float inner = 0.72f, radius = 0.22f;
            try {
                String s = cfg().get("iconrectinner");
                if (s != null && !s.trim().isEmpty()) {
                    inner = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconrectradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (inner <= 0.2f || inner > 1f) {
                inner = 0.72f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }

            // vivo �����������������������������������������
            int[] vpx = new int[w * h];
            vivo.getPixels(vpx, 0, w, 0, 0, w, h);
            int vMinX = w, vMinY = h, vMaxX = -1, vMaxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((vpx[row + x] >>> 24) > 10) {
                        if (x < vMinX) vMinX = x;
                        if (x > vMaxX) vMaxX = x;
                        if (y < vMinY) vMinY = y;
                        if (y > vMaxY) vMaxY = y;
                    }
                }
            }
            if (vMaxX < 0) {
                return null;
            }
            int side = Math.min(vMaxX - vMinX + 1, vMaxY - vMinY + 1);
            if (side < 16) {
                return null;
            }
            int cx = (vMinX + vMaxX) / 2, cy = (vMinY + vMaxY) / 2;

            // 1) 鍘熷鍥炬爣 鈫?姝ｆ柟褰?鐭╁舰鐢诲竷"
            Bitmap raw2 = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas rc = new Canvas(raw2);
            if (cfgInt("iconsave", 0) == 1) {
                try {
                    Bitmap direct = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                    Canvas dc = new Canvas(direct);
                    rd.setBounds(0, 0, side, side);
                    rd.draw(dc);
                    saveBitmap(direct, "rect_direct_" + pkg);
                } catch (Throwable ignored) {
                }
            }
            if (rd instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                // direct draw is the real composition; splitting bg/fg yields a black plate on some apps
                rd.setBounds(0, 0, side, side);
                rd.draw(rc);
            } else {
                int iw = rd.getIntrinsicWidth(), ih = rd.getIntrinsicHeight();
                if (iw <= 0 || ih <= 0) {
                    iw = side;
                    ih = side;
                }
                float k = Math.min(side / (float) iw, side / (float) ih);
                int dw = Math.max(1, Math.round(iw * k)), dh = Math.max(1, Math.round(ih * k));
                rc.save();
                rc.translate((side - dw) / 2f, (side - dh) / 2f);
                rd.setBounds(0, 0, dw, dh);
                rd.draw(rc);
                rc.restore();
            }

            // 2) 缁熶竴灏哄 + 鑷繁鍒囧渾瑙?
            int box = Math.max(16, Math.round(side * inner));
            int bx = cx - box / 2, by = cy - box / 2;
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            android.graphics.Path p = new android.graphics.Path();
            float rr = radius * box;
            p.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = oc.save();
            oc.clipPath(p);
            android.graphics.Paint bp = new android.graphics.Paint(
                    android.graphics.Paint.FILTER_BITMAP_FLAG);
            oc.drawBitmap(raw2, new Rect(0, 0, side, side), new Rect(bx, by, bx + box, by + box), bp);
            oc.restoreToCount(sc);

            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(raw2, "rect_src_" + pkg);
                saveBitmap(out, "rect_out_" + pkg);
            }
            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONRECT err " + t);
            return null;
        }
    }

    /**
     * 修法 iconfolder（cfg: iconfolder=1 总开关，默认 0；iconfolderpkgs 包名白名单，逗号分隔）：
     * ��������ͨͼ��ֱ������"��������ͼ��"����·������������������������һ��Բ����
     *
     * 两条路径的差别（2026-11-23 取证）：
     *   桌面 ItemIcon/ComponentIcon -> framework com.vivo.content.IconRedrawManger.createIconBitmap
     *       判定 isNeedRedraw -> isThemePackageIcon(pkg)：只要包在 VivoTheme.mSystemAppInThemeList
     *       名单里就返回 true（"主题供图，跳过重绘"），**不检查主题里到底有没有这张 PNG**，
     *       于是 drawableToBitmap(原图,true) 拉满 mIconSize(240) 直接返回 = 未 mask 的满版方图。
     *   文件夹 ContainerForIconInFolder.m(info) -> e8.b.F().E(info) -> a8.d/a8.f ->
     *       launcher 自带的那份 com.example.iconredrawmanager.IconRedrawManager.createIconBitmap(...)
     *       判定 isThemePackageIconRedraw(pkg,isRedrawThirdApp)：<主题目录>icons/<pkg>.png 真的存在
     *       才算"主题供图"，本机主题没这张 PNG -> false -> 走 redrawIcon（mask + 留白 + vivo 圆角）。
     * 所以"复用文件夹那条路径" = 在桌面图标刷新入口直接调 e8.b.F().E(info) 拿位图。
     * 只替换出参 drawable，尺寸用原来那份 drawable 的 intrinsic（桌面宫格 = 198x230），不叠加缩放。
     */
    private static Object folderPathIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof Drawable)) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            if (info == null) {
                return null;
            }
            String pkg;
            try {
                pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            } catch (Throwable t) {
                return null;
            }
            if (pkg == null || pkg.isEmpty() || "null".equals(pkg)) {
                return null;
            }
            String only = cfgStr("iconfolderpkgs", "");
            if (!only.trim().isEmpty() && !isPkgIn(only, pkg)) {
                return null;
            }
            Object cached = FOLDER_BD_CACHE.get(pkg);
            if (cached instanceof Drawable) {
                return cached;
            }
            // 文件夹那条路径：e8.b.F() 单例 -> E(f8.g) 取位图
            Object prov = XposedHelpers.callStaticMethod(XposedHelpers.findClass("e8.b", cl), "F");
            if (prov == null) {
                return null;
            }
            Object bmpObj = XposedHelpers.callMethod(prov, "E", info);
            if (!(bmpObj instanceof Bitmap)) {
                return null;
            }
            Bitmap src = (Bitmap) bmpObj;
            if (src.isRecycled() || src.getWidth() <= 0 || src.getHeight() <= 0) {
                return null;
            }
            Drawable in = (Drawable) drawable;
            int tw = in.getIntrinsicWidth(), th = in.getIntrinsicHeight();
            if (tw <= 0 || th <= 0) {
                tw = src.getWidth();
                th = src.getHeight();
            }
            int bw = src.getWidth(), bh = src.getHeight();
            Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            Canvas cv = new Canvas(out);
            float sc = Math.min((float) tw / bw, (float) th / bh);
            int dw = Math.max(1, Math.round(bw * sc)), dh = Math.max(1, Math.round(bh * sc));
            int dx = (tw - dw) / 2, dy = (th - dh) / 2;
            cv.drawBitmap(src, new Rect(0, 0, bw, bh), new Rect(dx, dy, dx + dw, dy + dh),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            cv.setBitmap(null);
            Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app, "getResources");
            Object nd;
            try {
                nd = XposedHelpers.newInstance(XposedHelpers.findClass("n7.g0", cl), res, out);
            } catch (Throwable t) {
                nd = new android.graphics.drawable.BitmapDrawable(res, out);
            }
            if (!(nd instanceof Drawable)) {
                return null;
            }
            ((Drawable) nd).setBounds(0, 0, tw, th);
            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(src, "folderpath_src_" + pkg);
                saveBitmap(out, "folderpath_out_" + pkg);
            }
            FOLDER_BD_CACHE.put(pkg, nd);
            log("ICONFOLDER pkg=" + pkg + " folderpath=" + bw + "x" + bh + " -> cell=" + tw + "x" + th);
            return nd;
        } catch (Throwable t) {
            log("ICONFOLDER err " + t);
            return null;
        }
    }

    private static final Map<String, Object> FOLDER_BD_CACHE = new HashMap<>();

    private static Object roundRectIcon(Object drawable, Object iconView, ClassLoader cl) {
        try {
            if (!(drawable instanceof android.graphics.drawable.BitmapDrawable)) {
                return null;
            }
            Bitmap vivo = ((android.graphics.drawable.BitmapDrawable) drawable).getBitmap();
            if (vivo == null || vivo.isRecycled()) {
                return null;
            }
            int w = vivo.getWidth(), h = vivo.getHeight();
            if (w <= 0 || h <= 0) {
                return null;
            }
            Object info = XposedHelpers.callMethod(iconView, "getInfo");
            String pkg;
            try {
                pkg = String.valueOf(XposedHelpers.callMethod(info, "getPackageName"));
            } catch (Throwable t2) {
                return null;
            }
            if (pkg == null || pkg.isEmpty() || "null".equals(pkg)) {
                return null;
            }
            String only = cfg().get("iconroundpkgs");
            if (only != null && !only.trim().isEmpty() && !isPkgIn(only, pkg)) {
                return null;
            }
            Object raw = RAW_ICON_CACHE.get(pkg);
            if (raw == null) {
                Object app = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Object pm = XposedHelpers.callMethod(app, "getPackageManager");
                Drawable d = (Drawable) XposedHelpers.callMethod(pm, "getApplicationIcon", pkg);
                raw = (d == null) ? Boolean.FALSE : d;
                RAW_ICON_CACHE.put(pkg, raw);
            }
            if (!(raw instanceof Drawable)) {
                return null;
            }
            Drawable rd = (Drawable) raw;
            float inner = 0.72f, radius = 0.22f;
            try {
                String s = cfg().get("iconroundinner");
                if (s != null && !s.trim().isEmpty()) {
                    inner = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconroundradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (inner <= 0.2f || inner > 1f) {
                inner = 0.72f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }

            // vivo ��������������������������������������������������������
            int[] vpx = new int[w * h];
            vivo.getPixels(vpx, 0, w, 0, 0, w, h);
            int vMinX = w, vMinY = h, vMaxX = -1, vMaxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if ((vpx[row + x] >>> 24) > 10) {
                        if (x < vMinX) vMinX = x;
                        if (x > vMaxX) vMaxX = x;
                        if (y < vMinY) vMinY = y;
                        if (y > vMaxY) vMaxY = y;
                    }
                }
            }
            if (vMaxX < 0) {
                return null;
            }
            int side = Math.min(vMaxX - vMinX + 1, vMaxY - vMinY + 1);
            if (side < 16) {
                return null;
            }
            int cx = (vMinX + vMaxX) / 2, cy = (vMinY + vMaxY) / 2;

            // 0) iconroundwhite=1锛氱櫧鑹插渾瑙掑簳鏉?+ 鍥炬爣鎸夈€岀敾甯冦€嶇粺涓€缂╂斁锛堟墍鏈夊浘鏍囨垚鍝佸昂瀵稿畬鍏ㄤ竴鑷达級
            if (cfgInt("iconroundwhite", 0) == 1) {
                float art = 1.0f;
                try {
                    String s = cfg().get("iconroundart");
                    if (s != null && !s.trim().isEmpty()) {
                        art = Float.parseFloat(s.trim());
                    }
                } catch (Throwable ignored) {
                }
                if (art <= 0.2f || art > 1.2f) {
                    art = 1.0f;
                }
                int box = Math.max(16, Math.round(side * inner));
                int bx = cx - box / 2, by = cy - box / 2;
                Bitmap outW = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas cw = new Canvas(outW);
                android.graphics.Path pw = new android.graphics.Path();
                float rw = radius * box;
                pw.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                        rw, rw, android.graphics.Path.Direction.CW);
                int scw = cw.save();
                cw.clipPath(pw);
                cw.drawColor(0xFFFFFFFF);

                // 鍥炬爣"鐢诲竷"锛氳嚜閫傚簲鎷嗗眰鐢绘弧锛涙櫘閫氬浘鏍囩瓑姣?contain 灞呬腑锛堜繚鐣欏叾璁捐鐣欑櫧锛?
                Bitmap srcW = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                Canvas sw = new Canvas(srcW);
                if (rd instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                    android.graphics.drawable.AdaptiveIconDrawable ai =
                            (android.graphics.drawable.AdaptiveIconDrawable) rd;
                    Drawable bg = null, fg = null;
                    try {
                        bg = ai.getBackground();
                        fg = ai.getForeground();
                    } catch (Throwable ignored) {
                    }
                    if (bg != null) {
                        // �����������������������������������������������������
                        Bitmap bgBmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
                        Canvas bc = new Canvas(bgBmp);
                        bg.setBounds(0, 0, side, side);
                        bg.draw(bc);
                        int[] bp = new int[side * side];
                        bgBmp.getPixels(bp, 0, side, 0, 0, side, side);
                        long lumSum = 0;
                        int lumN = 0;
                        for (int i = 0; i < bp.length; i += 3) {
                            int col = bp[i];
                            if ((col >>> 24) > 40) {
                                lumSum += ((col >> 16) & 0xff) * 3L
                                        + ((col >> 8) & 0xff) * 4L + (col & 0xff);
                                lumN++;
                            }
                        }
                        float lum = lumN > 0 ? (lumSum / (float) lumN / 8f / 255f) : 1f;
                        if (lum >= 0.28f) {
                            sw.drawBitmap(bgBmp, 0, 0, null);
                        }
                    }
                    if (fg != null) {
                        fg.setBounds(0, 0, side, side);
                        fg.draw(sw);
                    }
                    if (bg == null && fg == null) {
                        rd.setBounds(0, 0, side, side);
                        rd.draw(sw);
                    }
                } else {
                    int iw = rd.getIntrinsicWidth(), ih = rd.getIntrinsicHeight();
                    if (iw <= 0 || ih <= 0) {
                        iw = side;
                        ih = side;
                    }
                    float k = Math.min(side / (float) iw, side / (float) ih);
                    int iwd = Math.max(1, Math.round(iw * k)), ihd = Math.max(1, Math.round(ih * k));
                    sw.save();
                    sw.translate((side - iwd) / 2f, (side - ihd) / 2f);
                    rd.setBounds(0, 0, iwd, ihd);
                    rd.draw(sw);
                    sw.restore();
                }
                // ������������������������������������������������������������������������������
                int[] sp = new int[side * side];
                srcW.getPixels(sp, 0, side, 0, 0, side, side);
                int c0 = sp[0];
                if ((c0 >>> 24) > 200) {
                    int r0 = (c0 >> 16) & 0xff, g0 = (c0 >> 8) & 0xff, b0 = c0 & 0xff;
                    float l0 = (r0 * 3 + g0 * 4 + b0) / 8f / 255f;
                    if (l0 < 0.25f) {
                        boolean[] seen = new boolean[sp.length];
                        int[] stack = new int[sp.length + 8];
                        int top = 0;
                        for (int x = 0; x < side; x++) {
                            stack[top++] = x;
                            stack[top++] = (side - 1) * side + x;
                        }
                        for (int y = 0; y < side; y++) {
                            stack[top++] = y * side;
                            stack[top++] = y * side + side - 1;
                        }
                        while (top > 0) {
                            int idx = stack[--top];
                            if (idx < 0 || idx >= sp.length || seen[idx]) {
                                continue;
                            }
                            seen[idx] = true;
                            int col = sp[idx];
                            if ((col >>> 24) <= 40) {
                                continue;
                            }
                            int r = (col >> 16) & 0xff, g = (col >> 8) & 0xff, b = col & 0xff;
                            if (Math.abs(r - r0) + Math.abs(g - g0) + Math.abs(b - b0) > 90) {
                                continue;
                            }
                            sp[idx] = 0xFFFFFFFF;
                            int x = idx % side, y = idx / side;
                            if (top < stack.length - 4) {
                                if (x > 0) stack[top++] = idx - 1;
                                if (x < side - 1) stack[top++] = idx + 1;
                                if (y > 0) stack[top++] = idx - side;
                                if (y < side - 1) stack[top++] = idx + side;
                            }
                        }
                        srcW.setPixels(sp, 0, side, 0, 0, side, side);
                    }
                }

                int asz = Math.max(1, Math.round(box * art));                int ax = bx + (box - asz) / 2, ay = by + (box - asz) / 2;
                android.graphics.Paint wp = new android.graphics.Paint(
                        android.graphics.Paint.FILTER_BITMAP_FLAG);
                cw.drawBitmap(srcW, new Rect(0, 0, side, side),
                        new Rect(ax, ay, ax + asz, ay + asz), wp);
                cw.restoreToCount(scw);
                if (cfgInt("iconsave", 0) == 1) {
                    saveBitmap(srcW, "round_src_" + pkg);
                    saveBitmap(outW, "round_out_" + pkg);
                }
                Object appW = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Resources resW = (Resources) XposedHelpers.callMethod(appW, "getResources");
                Class<?> g0W = XposedHelpers.findClass("n7.g0", cl);
                Object ndW = XposedHelpers.newInstance(g0W, resW, outW);
                ((Drawable) ndW).setBounds(0, 0, w, h);
                return ndW;
            }

            // 1) 鍘熷搴旂敤鍥炬爣 鈫?side脳side
            //    鑷€傚簲鍥炬爣涓嶈兘鐩存帴 draw锛堜細濂楃郴缁熷浘鏍囪挋鐗?鈫?鑺辩摚/寮傚舰锛夛紝蹇呴』鑳屾櫙灞?鍓嶆櫙灞傚垎鍒敾婊?
            Bitmap src = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas sc = new Canvas(src);
            boolean adaptive = rd instanceof android.graphics.drawable.AdaptiveIconDrawable;
            if (adaptive) {
                android.graphics.drawable.AdaptiveIconDrawable ai =
                        (android.graphics.drawable.AdaptiveIconDrawable) rd;
                Drawable bg = null, fg = null;
                try {
                    bg = ai.getBackground();
                    fg = ai.getForeground();
                } catch (Throwable ignored) {
                }
                if (bg != null) {
                    bg.setBounds(0, 0, side, side);
                    bg.draw(sc);
                }
                if (fg != null) {
                    fg.setBounds(0, 0, side, side);
                    fg.draw(sc);
                }
                if (bg == null && fg == null) {
                    rd.setBounds(0, 0, side, side);
                    rd.draw(sc);
                }
            } else {
                rd.setBounds(0, 0, side, side);
                rd.draw(sc);
                // ������?+ ����������������������������������������?vivo ����������
                int opaque = 0;
                int[] probe = new int[side * side];
                src.getPixels(probe, 0, side, 0, 0, side, side);
                for (int i = 0; i < probe.length; i++) {
                    if ((probe[i] >>> 24) > 40) {
                        opaque++;
                    }
                }
                if (opaque < probe.length * 0.45f) {
                    return null;
                }
            }

            // 2) 鍐呭 bbox锛堥€忔槑杈逛笉鐣欙級
            int[] px = new int[side * side];
            src.getPixels(px, 0, side, 0, 0, side, side);
            int minX = side, minY = side, maxX = -1, maxY = -1;
            for (int y = 0; y < side; y++) {
                int row = y * side;
                for (int x = 0; x < side; x++) {
                    if ((px[row + x] >>> 24) > 10) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                return null;
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;

            // 3') iconroundfill=1锛堟帹鑽愶級锛氫笉鐚滃簳鑹?鈥斺€?鍐呭閾烘弧姝ｆ柟褰?+ 鑷繁瑁佷竴灏忓湀 + 鍦嗚
            if (cfgInt("iconroundfill", 1) == 1) {
                float crop = 0.06f;
                try {
                    String s = cfg().get("iconroundcrop");
                    if (s != null && !s.trim().isEmpty()) {
                        crop = Float.parseFloat(s.trim());
                    }
                } catch (Throwable ignored) {
                }
                if (crop < 0f || crop > 0.25f) {
                    crop = 0.06f;
                }
                int box = Math.max(16, Math.round(side * inner));
                int left2 = cx - box / 2, top2 = cy - box / 2;
                Bitmap out2 = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                Canvas oc2 = new Canvas(out2);
                int save2 = oc2.save();
                android.graphics.Path p2 = new android.graphics.Path();
                float r2 = radius * box;
                p2.addRoundRect(new android.graphics.RectF(left2, top2, left2 + box, top2 + box),
                        r2, r2, android.graphics.Path.Direction.CW);
                oc2.clipPath(p2);
                // ����������������������� + �������������������������������€�����
                float f2 = (box * (1f + crop)) / Math.min(bw, bh);
                int dw = Math.max(1, Math.round(bw * f2));
                int dh = Math.max(1, Math.round(bh * f2));
                int dl = left2 + (box - dw) / 2, dt = top2 + (box - dh) / 2;
                android.graphics.Paint bp2 = new android.graphics.Paint(
                        android.graphics.Paint.FILTER_BITMAP_FLAG);
                oc2.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1),
                        new Rect(dl, dt, dl + dw, dt + dh), bp2);
                oc2.restoreToCount(save2);
                if (cfgInt("iconsave", 0) == 1) {
                    saveBitmap(src, "round_src_" + pkg);
                    saveBitmap(out2, "round_out_" + pkg);
                }
                Object appF = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                        "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
                Resources resF = (Resources) XposedHelpers.callMethod(appF, "getResources");
                Class<?> g0F = XposedHelpers.findClass("n7.g0", cl);
                Object ndF = XposedHelpers.newInstance(g0F, resF, out2);
                ((Drawable) ndF).setBounds(0, 0, w, h);
                return ndF;
            }

            // 3) 鍐呭缂╁埌 inner*side锛屽眳涓?
            float f = (side * inner) / Math.max(bw, bh);
            int nw = Math.max(1, Math.round(bw * f));
            int nh = Math.max(1, Math.round(bh * f));
            Bitmap content = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888);
            Canvas cc = new Canvas(content);
            android.graphics.Paint bp = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            cc.drawBitmap(src, new Rect(minX, minY, maxX + 1, maxY + 1), new Rect(0, 0, nw, nh), bp);

            // 4) 杈圭紭寤跺睍閾烘弧 side脳side锛堝厛閾虹洏瀛愬簳鑹诧紝鍦嗚澶勪笉浼氶湶閫忔槑锛?
            int x0 = (side - nw) / 2, y0 = (side - nh) / 2;
            Bitmap ext = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas ec = new Canvas(ext);
            // ��������������������������€������������������������������������€�����������?
            int plate = modeColor(px, side, side, minX, minY, maxX, maxY);
            if (plate == 0) {
                int kin = Math.max(2, side / 25);
                plate = boundaryColor(px, side, side,
                        Math.min(minX + kin, maxX), Math.min(minY + kin, maxY),
                        Math.max(maxX - kin, minX), Math.max(maxY - kin, minY));
            }
            if (plate == 0) {
                plate = edgePlateColor(px, side, side);
            }
            if (plate != 0) {
                android.graphics.Paint fill = new android.graphics.Paint();
                fill.setColor(plate);
                ec.drawRect(0, 0, side, side, fill);
            }
            ec.drawBitmap(content, x0, y0, null);
            if (cfgInt("iconroundextend", 0) == 1) {
                drawEdgeExtend(ec, content, x0, y0, nw, nh, side);
            }

            // 5) 鍦嗚鐭╁舰瑁佸垏 + 鏀惧洖 vivo 鍐呭鍖轰腑蹇?
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(out);
            int left = cx - side / 2, top = cy - side / 2;
            int saveCount = oc.save();
            android.graphics.Path path = new android.graphics.Path();
            float rr = radius * side;
            path.addRoundRect(new android.graphics.RectF(left, top, left + side, top + side),
                    rr, rr, android.graphics.Path.Direction.CW);
            oc.clipPath(path);
            oc.drawBitmap(ext, left, top, null);

            // 6) 鍙€夛細濂?vivo 鐨?alpha 钂欑増锛堜繚璇佸舰鐘朵笌妗岄潰椋庢牸瀹屽叏涓€鑷达級
            if (cfgInt("iconroundmask", 1) == 1) {
                android.graphics.Paint mp = new android.graphics.Paint();
                mp.setXfermode(new android.graphics.PorterDuffXfermode(
                        android.graphics.PorterDuff.Mode.DST_IN));
                oc.drawBitmap(vivo, 0, 0, mp);
            }
            oc.restoreToCount(saveCount);

            if (cfgInt("iconsave", 0) == 1) {
                saveBitmap(src, "round_src_" + pkg);
                saveBitmap(out, "round_out_" + pkg);
            }

            Object app2 = XposedHelpers.callStaticMethod(XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl), "d");
            Resources res = (Resources) XposedHelpers.callMethod(app2, "getResources");
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            Object nd = XposedHelpers.newInstance(g0, res, out);
            ((Drawable) nd).setBounds(0, 0, w, h);
            return nd;
        } catch (Throwable t) {
            log("ICONROUND err " + t);
            return null;
        }
    }

    private static boolean isPkgIn(String list, String pkg) {
        for (String s : list.split(",")) {
            if (s.trim().equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private void hookIconDebug(final ClassLoader cl) {
        final Class<?> itemIcon;
        try {
            itemIcon = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherIcon.ui.icon.ItemIcon", cl);
        } catch (Throwable t) {
            log("hookIconDebug find ItemIcon FAILED " + t);
            return;
        }

        // 1) updateIcon 鍏ュ彛锛氱湅鍘熷 drawable 涓庢渶缁?field
        try {
            XposedBridge.hookAllMethods(itemIcon, "x7", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        Object fin = XposedHelpers.getObjectField(p.thisObject, "c");
                        log("ICONDBG x7 " + iconTitle(p.thisObject)
                                + " arg=" + drawableInfo(p.args.length > 0 ? p.args[0] : null)
                                + " final=" + drawableInfo(fin));
                        if (cfgInt("iconsave", 0) == 1 && fin instanceof Drawable) {
                            saveDrawable((Drawable) fin, iconTitle(p.thisObject));
                        }
                    } catch (Throwable t) {
                        log("ICONDBG x7 " + iconTitle(p.thisObject)
                                + " arg=" + drawableInfo(p.args.length > 0 ? p.args[0] : null)
                                + " fieldErr=" + t);
                    }
                }
            });
            log("hooked ItemIcon.x7");
        } catch (Throwable t) {
            log("hook ItemIcon.x7 FAILED " + t);
        }

        // 2) ���������������E6(drawable)��������������� drawable
        try {
            XposedBridge.hookAllMethods(itemIcon, "E6", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        // 首选修法 iconfolder=1（默认 0）：直接复用"文件夹内图标"那条路径的位图，
                        // ������������/��Բ��������ͼ����������ͼ������ͬһ����Ⱦ·����
                        if (cfgInt("iconfolder", 0) == 1) {
                            Object fp = folderPathIcon(
                                    p.args.length > 0 ? p.args[0] : null, p.thisObject, cl);
                            if (fp != null) {
                                p.args[0] = fp;
                                return;
                            }
                        }
                        // �����������������������������������������������?
                        // only rescale vivo bitmap + uniform corner: colors are always correct
                        if (cfgInt("iconsmart", 0) == 1) {
                            Object sm = smartIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (sm != null) {
                                p.args[0] = sm;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONSMART E6 " + iconTitle(p.thisObject));
                                }
                                return;
                            }
                        }
                        if (cfgInt("iconwhite", 0) == 1) {
                            Object wi = whitePlateIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (wi != null) {
                                p.args[0] = wi;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONWHITE E6 " + iconTitle(p.thisObject));
                                }
                                return;
                            }
                        }
                        if (cfgInt("iconvivo", 0) == 1) {
                            Object vi = vivoIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (vi != null) {
                                p.args[0] = vi;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONVIVO E6 " + iconTitle(p.thisObject));
                                }
                                return;
                            }
                        }
                        if (cfgInt("iconrect", 0) == 1) {
                            Object ri = rectIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (ri != null) {
                                p.args[0] = ri;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONRECT E6 " + iconTitle(p.thisObject));
                                }
                                return;
                            }
                        }
                        // ��������������������������������������� vivo ��������������?
                        if (cfgInt("iconround", 0) == 1) {
                            Object rr = roundRectIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (rr != null) {
                                p.args[0] = rr;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONROUND E6 " + iconTitle(p.thisObject));
                                }
                                return;
                            }
                        }
                        if (cfgInt("iconprobe", 0) == 1) {
                            probeAppIcon(p.thisObject, cl);
                        }
                        if (cfgInt("iconautofix", 0) == 1) {
                            Object af = autoFixIfZoomed(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (af != null) {
                                p.args[0] = af;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONAUTOFIX E6 " + iconTitle(p.thisObject));
                                }
                            }
                        }
                        if (cfgInt("iconremask", 0) == 1) {
                            Object rm = remaskFromRawIcon(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (rm != null) {
                                p.args[0] = rm;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONREMASK E6 " + iconTitle(p.thisObject));
                                }
                            }
                        }
                        if (cfgInt("iconcropfix", 0) == 1) {
                            float fs = 0f;
                            try {
                                String s = cfg().get("iconfinalscale");
                                if (s != null) {
                                    fs = Float.parseFloat(s.trim());
                                }
                            } catch (Throwable ignored) {
                            }
                            if (fs > 0f && p.args.length > 0) {
                                Object sm = scaleCellBitmap(p.args[0], fs, cl);
                                if (sm != null) {
                                    p.args[0] = sm;
                                }
                            }
                        }
                        if (cfgInt("iconvec", 0) == 1) {
                            Object rv = shrinkVectorArtwork(p.args.length > 0 ? p.args[0] : null,
                                    p.thisObject, cl);
                            if (rv != null) {
                                p.args[0] = rv;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONVEC E6 " + iconTitle(p.thisObject));
                                }
                            }
                        }
                        if (cfgInt("iconnorm", 0) == 0) {
                            return;
                        }
                        if (p.args.length == 0 || p.args[0] == null) {
                            return;
                        }
                        Object nd = normalizeCellDrawable(p.args[0], cl);
                        if (nd != null) {
                            p.args[0] = nd;
                            if (cfgInt("iconlog", 1) != 0) {
                                log("ICONNORM E6 " + iconTitle(p.thisObject)
                                        + " " + drawableInfo(p.args[0]));
                            }
                        }
                    } catch (Throwable t) {
                        log("ICONNORM E6 err " + t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        log("ICONDBG E6 " + iconTitle(p.thisObject)
                                + " in=" + drawableInfo(p.args.length > 0 ? p.args[0] : null));
                        if (cfgInt("iconsave", 0) == 1 && p.args.length > 0
                                && p.args[0] instanceof Drawable) {
                            saveDrawable((Drawable) p.args[0], "e6_" + iconTitle(p.thisObject));
                        }
                    } catch (Throwable t) {
                    }
                }
            });
            log("hooked ItemIcon.E6");
        } catch (Throwable t) {
            log("hook ItemIcon.E6 FAILED " + t);
        }

        // 3) cache 璺緞
        try {
            XposedBridge.hookAllMethods(itemIcon, "setCompoundDrawablesFromCache", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        log("ICONDBG cache " + iconTitle(p.thisObject)
                                + " d=" + drawableInfo(p.args.length > 0 ? p.args[0] : null)
                                + " field=" + drawableInfo(XposedHelpers.getObjectField(p.thisObject, "c")));
                    } catch (Throwable t) {
                    }
                }
            });
            log("hooked ItemIcon.setCompoundDrawablesFromCache");
        } catch (Throwable t) {
            log("hook setCompoundDrawablesFromCache FAILED " + t);
        }

        // 4) vivo �����������������i6.a ���������� createIconBitmap�?
        try {
            final Class<?> i6a = XposedHelpers.findClass("i6.a", cl);
            XposedBridge.hookAllMethods(i6a, "d", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconsave", 0) != 0) {
                        try {
                            Object d = null;
                            String pkg = "?";
                            for (Object a : p.args) {
                                if (a instanceof Drawable && d == null) {
                                    d = a;
                                }
                            }
                            if (p.args.length > 1 && p.args[1] instanceof String) {
                                pkg = (String) p.args[1];
                            }
                            if (d != null) {
                                Drawable dr = (Drawable) d;
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONARG " + pkg + " " + dr.getClass().getName()
                                            + " intr=" + dr.getIntrinsicWidth() + "x" + dr.getIntrinsicHeight());
                                }
                                Bitmap bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888);
                                Canvas c = new Canvas(bmp);
                                dr.setBounds(0, 0, 240, 240);
                                dr.draw(c);
                                saveBitmap(bmp, "raw_" + pkg);
                            }
                        } catch (Throwable t) {
                        }
                    }
                    // ��������������� vivo ��������������������������?������?������?
                    if (cfgInt("iconvecbmp", 0) == 1) {
                        try {
                            for (int i = 0; i < p.args.length; i++) {
                                Object a = p.args[i];
                                if (a instanceof Drawable) {
                                    Drawable nd = vectorToBitmap((Drawable) a, cl);
                                    if (nd != null) {
                                        p.args[i] = nd;
                                        if (cfgInt("iconlog", 1) != 0) {
                                            log("ICONVECBMP replaced " + a.getClass().getSimpleName());
                                        }
                                    }
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                        }
                    }
                    if (cfgInt("iconcropfix", 0) == 1) {
                        try {
                            for (int i = 0; i < p.args.length; i++) {
                                Object a = p.args[i];
                                if (!(a instanceof Drawable)) {
                                    continue;
                                }
                                String pkC = "?";
                                for (Object o : p.args) {
                                    if (o instanceof String && ((String) o).contains(".")) {
                                        pkC = (String) o;
                                        break;
                                    }
                                }
                                if (!pkgAllowed(pkC)) {
                                    break; // �������������
                                }
                                boolean isBitmap = a instanceof android.graphics.drawable.BitmapDrawable;
                                boolean isAdaptive = a instanceof android.graphics.drawable.AdaptiveIconDrawable;
                                if (a instanceof android.graphics.drawable.VectorDrawable) {
                                    Drawable nv = plateShrinkToBitmap((Drawable) a, cl);
                                    if (nv != null) {
                                        p.args[i] = nv;
                                        if (cfgInt("iconlog", 1) != 0) {
                                            log("ICONCROP vec " + pkC);
                                        }
                                    } else if (cfgInt("iconlog", 1) != 0) {
                                        log("ICONCROP vec skip " + pkC);
                                    }
                                    break;
                                }
                                if (cfgInt("iconcroplegacy", 0) == 1) {
                                    if (!isBitmap) {
                                        break; // ����€���������
                                    }
                                } else if (!isBitmap && !isAdaptive) {
                                    break;
                                }
                                int maxIntr = 150;
                                try {
                                    String s = cfg().get("iconcropmaxintr");
                                    if (s != null) {
                                        maxIntr = Integer.parseInt(s.trim());
                                    }
                                } catch (Throwable ignored) {
                                }
                                int iw = ((Drawable) a).getIntrinsicWidth();
                                if (isBitmap && maxIntr > 0 && (iw <= 0 || iw > maxIntr)) {
                                    break; // ���������������"���������?�����������€�������������������
                                }
                                Drawable nd = cropCompensate((Drawable) a, cl);
                                if (nd != null) {
                                    p.args[i] = nd;
                                    if (cfgInt("iconlog", 1) != 0) {
                                        String pk = "?";
                                        for (Object o : p.args) {
                                            if (o instanceof String && ((String) o).contains(".")) {
                                                pk = (String) o;
                                                break;
                                            }
                                        }
                                        log("ICONCROP replaced " + pk + " " + a.getClass().getSimpleName());
                                    }
                                } else if (cfgInt("iconlog", 1) != 0) {
                                    String pk = "?";
                                    for (Object o : p.args) {
                                        if (o instanceof String && ((String) o).contains(".")) {
                                            pk = (String) o;
                                            break;
                                        }
                                    }
                                    log("ICONCROP skip " + pk);
                                }
                                break;
                            }
                        } catch (Throwable t) {
                        }
                    }
                    if (cfgInt("iconvecin", 0) == 1) {
                        try {
                            for (int i = 0; i < p.args.length; i++) {
                                Object a = p.args[i];
                                if (a instanceof Drawable
                                        && (a instanceof android.graphics.drawable.VectorDrawable
                                        || a instanceof android.graphics.drawable.LayerDrawable)) {
                                    Drawable nd = plateShrinkToBitmap((Drawable) a, cl);
                                    if (nd != null) {
                                        p.args[i] = nd;
                                        if (cfgInt("iconlog", 1) != 0) {
                                            log("ICONVECIN replaced " + a.getClass().getSimpleName());
                                        }
                                    }
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                        }
                    }
                    if (cfgInt("iconpad2", 0) == 1) {
                        try {
                            for (int i = 0; i < p.args.length; i++) {
                                Object a = p.args[i];
                                if (a instanceof Drawable && !(a instanceof IconPadDrawable)) {
                                    Drawable nd = padIcon((Drawable) a, cl);
                                    if (nd != null) {
                                        p.args[i] = nd;
                                    }
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                            log("ICONPAD2 err " + t);
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        log("ICONREDRAW d " + argsText(p) + " -> " + resultText(p));
                        if (cfgInt("iconsave", 0) == 1 && p.getResult() instanceof Bitmap) {
                            saveBitmap((Bitmap) p.getResult(), "redraw_" + argsText(p).replace(' ', '_'));
                        }
                    } catch (Throwable t) {
                        log("ICONREDRAW d err " + t);
                    }
                }
            });
            for (final String mn : new String[]{"a", "b", "c", "e", "f"}) {
                XposedBridge.hookAllMethods(i6a, mn, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        if (cfgInt("iconlog", 1) == 0) {
                            return;
                        }
                        try {
                            log("ICONREDRAW " + mn + " " + argsText(p) + " -> " + resultText(p));
                        } catch (Throwable t) {
                        }
                    }
                });
            }
            log("hooked i6.a.*");
        } catch (Throwable t) {
            log("hook i6.a FAILED " + t);
        }

        // 5) com.example.iconredrawmanager.IconRedrawManager#createIconBitmap 鍚勯噸杞?
        try {
            Class<?> irm = XposedHelpers.findClass(
                    "com.example.iconredrawmanager.IconRedrawManager", cl);
            XposedBridge.hookAllMethods(irm, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        log("ICONREDRAW irm." + p.method.getName() + "(" + p.args.length
                                + " args) " + argsText(p) + " -> " + resultText(p));
                        if (cfgInt("iconsave", 0) == 1 && p.getResult() instanceof Bitmap) {
                            saveBitmap((Bitmap) p.getResult(), "irm_" + argsText(p).replace(' ', '_'));
                        }
                    } catch (Throwable t) {
                    }
                }
            });
            log("hooked IconRedrawManager.createIconBitmap");
        } catch (Throwable t) {
            log("hook IconRedrawManager FAILED " + t);
        }

        // 6) 璋佸垱寤轰簡 198x230 鐨勫浘鏍囦綅鍥撅紵锛堟墦涓€娆℃爤锛?
        try {
            Class<?> g0 = XposedHelpers.findClass("n7.g0", cl);
            XposedBridge.hookAllConstructors(g0, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconstack", 0) == 0) {
                        return;
                    }
                    try {
                        Bitmap bmp = null;
                        for (Object a : p.args) {
                            if (a instanceof Bitmap) {
                                bmp = (Bitmap) a;
                            }
                        }
                        if (bmp == null || bmp.getWidth() != 240) {
                            return;
                        }
                        if (STACK_COUNT.incrementAndGet() > 6) {
                            return;
                        }
                        java.io.StringWriter sw = new java.io.StringWriter();
                        new Throwable("stack").printStackTrace(new java.io.PrintWriter(sw));
                        String[] lines = sw.toString().split("\n");
                        StringBuilder sb = new StringBuilder("ICONSTACK 198x" + bmp.getHeight() + "\n");
                        for (int i = 0; i < Math.min(lines.length, 16); i++) {
                            sb.append("   ").append(lines[i].trim()).append('\n');
                        }
                        log(sb.toString());
                    } catch (Throwable t) {
                    }
                }
            });
            log("hooked n7.g0 constructors");
        } catch (Throwable t) {
            log("hook n7.g0 FAILED " + t);
        }

        // 7) MorphItemIcon.m9锛氱湅 presenter 缁欑殑 drawable 灏哄
        try {
            Class<?> morph = XposedHelpers.findClass(
                    "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon", cl);
            XposedBridge.hookAllMethods(morph, "m9", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    // Dock「设置」不走 ItemIcon.E6，只在这里能改到它
                    try {
                        if (cfgInt("iconsmart", 0) == 1) {
                            Object info2 = XposedHelpers.callMethod(p.thisObject, "getInfo");
                            String pk2 = String.valueOf(XposedHelpers.callMethod(info2, "getPackageName"));
                            if ("com.android.settings".equals(pk2)) {
                                for (int i = 0; i < p.args.length; i++) {
                                    if (p.args[i] instanceof Drawable) {
                                        // same entry as E6 (seticonmode 0/1/2 + theme gate + fixed art)
                                        Object sm2 = settingsIconFix(p.args[i], cl, "m9");
                                        if (sm2 != null) {
                                            p.args[i] = sm2;
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        Object presenter = XposedHelpers.callMethod(p.thisObject, "getPresenter");
                        log("ICONM9 " + iconTitle(p.thisObject)
                                + " d0=" + drawableInfo(p.args.length > 0 ? p.args[0] : null)
                                + " d2=" + drawableInfo(p.args.length > 2 ? p.args[2] : null)
                                + " presenter=" + (presenter == null ? "null" : presenter.getClass().getName()));
                    } catch (Throwable t) {
                        log("ICONM9 err " + t);
                    }
                }
            });
            log("hooked MorphItemIcon.m9");
        } catch (Throwable t) {
            log("hook MorphItemIcon.m9 FAILED " + t);
        }

        // 8) �������i5.a#e/b �����������������������������������������?drawable
        try {
            Class<?> i5a = XposedHelpers.findClass("i5.a", cl);
            for (final String mn : new String[]{"e", "b"}) {
                XposedBridge.hookAllMethods(i5a, mn, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (cfgInt("iconpad", 0) == 0) {
                                return;
                            }
                            Object r = p.getResult();
                            if (!(r instanceof Drawable) || r instanceof IconPadDrawable) {
                                return;
                            }
                            Drawable nd = padIcon((Drawable) r, cl);
                            if (nd != null) {
                                p.setResult(nd);
                                if (cfgInt("iconlog", 1) != 0) {
                                    log("ICONPAD i5.a." + mn + " wrapped " + r.getClass().getSimpleName());
                                }
                            }
                        } catch (Throwable t) {
                        }
                    }
                });
            }
            log("hooked i5.a.e/b (icon pad)");
        } catch (Throwable t) {
            log("hook i5.a FAILED " + t);
        }
    }

    /**
     * 诊断（cfg icontrace=1）：记录桌面试图读取的主题图标文件路径，
     * 用来确认 launcher 到底从哪个目录找 <pkg>.png（/system/etc/theme/style/N/icons vs /data/bbkcore/theme/icons）。
     */
    private void hookIconTrace(final ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(
                    XposedHelpers.findClass("android.graphics.BitmapFactory", cl),
                    "decodeFile", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                Object a = p.args.length > 0 ? p.args[0] : null;
                                if (!(a instanceof String)) {
                                    return;
                                }
                                String path = (String) a;
                                if (path.indexOf("/icons/") < 0) {
                                    return;
                                }
                                if (cfgInt("icontracestack", 0) == 1
                                        && (path.indexOf("copilot") >= 0
                                        || path.indexOf("vivo.space") >= 0
                                        || path.indexOf("bbk.appstore") >= 0)) {
                                    StackTraceElement[] st = new Throwable().getStackTrace();
                                    StringBuilder sb = new StringBuilder("ICONTRACESTK " + path);
                                    for (int i = 0; i < Math.min(st.length, 12); i++) {
                                        sb.append("\n    ").append(st[i].getClassName())
                                                .append('.').append(st[i].getMethodName())
                                                .append(':').append(st[i].getLineNumber());
                                    }
                                    log(sb.toString());
                                }
                                log("ICONTRACE " + path);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("hooked BitmapFactory.decodeFile(trace)");
        } catch (Throwable t) {
            log("hook icontrace FAILED " + t);
        }
    }

    /**
     * 强制走 vivo 主题图标（cfg iconforce=1，默认关）。
     *
     * ������ʵ������framework �� com.vivo.content.IconRedrawManger.createIconBitmap() ��
     * launcher / �������� / ���� ������ͼ��������
     *      isNeedRedraw(pkg, act) && !initFailed() -> redrawIcon()  (mask + ����������)
     *      否则 drawableToBitmap(入参 drawable) 拉满 mIconSize 直接返回
     * isNeedRedraw() 的判据是 isThemePackageIcon(pkg)：只要主题包里有
     *      <VivoTheme.getThemePath()>/icons/<pkg>.png
     * ����Ϊ"��������ͼ������������"�������������� launcher ������������ͼ����Դ
     * （/data/bbkcore/download/style/N/icons、/system/etc/theme/style/1/icons ...）
     * 并不等于主题包全集，于是 com.vivo.ai.copilot / com.vivo.space(官网) 这类
     * ֻ��������ȫ��������������������Ӧ������������ͼ�� -> ֱ������������ƫ����
     *
     * 修法（不自己算缩放/圆角）：既然 isThemePackageIcon 已经确认主题包里有这张图，
     * 就直接把那张 vivo 官方 PNG 画进 mIconSize 画布当结果返回 —— 与"日历/应用商店"
     * 那批图标用的是同一套美术资源（240x240、内容 198x198、留白 21px）。
     */
    private void hookIconForce(final ClassLoader cl) {
        final Class<?> irm;
        try {
            irm = XposedHelpers.findClass("com.vivo.content.IconRedrawManger", cl);
        } catch (Throwable t) {
            log("ICONFORCE no IconRedrawManger " + t);
            return;
        }
        Object ctx = launcherCtx(cl);
        if (ctx == null) {
            try {
                ctx = XposedHelpers.callStaticMethod(
                        XposedHelpers.findClass("android.app.ActivityThread", cl),
                        "currentApplication");
            } catch (Throwable ignored) {
            }
        }
        FORCE_CTX = ctx;
        try {
            XposedBridge.hookAllMethods(irm, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.getResult() instanceof Bitmap)) {
                            return;
                        }                        if (p.args.length < 4) {
                            return;
                        }
                        String pkg = p.args[2] instanceof String ? (String) p.args[2] : null;
                        String act = p.args[3] instanceof String ? (String) p.args[3] : null;
                        if (pkg == null || pkg.isEmpty()) {
                            return;
                        }
                        String allow = cfgStr("iconforcepkgs", "");
                        if (!allow.isEmpty() && !isPkgIn(allow, pkg)) {
                            return;
                        }
                        Object need = XposedHelpers.callMethod(p.thisObject, "isNeedRedraw",
                                pkg, act);
                        if (Boolean.TRUE.equals(need)) {
                            // �������� vivo ����������ԭ��
                            return;
                        }
                        Object failed = XposedHelpers.callMethod(p.thisObject, "initFailed");
                        if (Boolean.TRUE.equals(failed)) {
                            return;
                        }
                        String themedPath = themePackPath(p.thisObject, pkg);
                        if (themedPath == null) {
                            if (cfgInt("iconforcelog", 1) != 0) {
                                log("ICONFORCE miss " + pkg);
                            }
                            return;
                        }
                        int size = XposedHelpers.getIntField(p.thisObject, "mIconSize");
                        if (size <= 0) {
                            size = 240;
                        }
                        Bitmap decoded = android.graphics.BitmapFactory.decodeFile(themedPath);
                        if (decoded == null) {
                            return;
                        }
                        Bitmap out = decoded;
                        if (decoded.getWidth() != size || decoded.getHeight() != size) {
                            out = Bitmap.createScaledBitmap(decoded, size, size, true);
                            decoded.recycle();
                        } else {
                            // ����һ������������ recycle ����ֵ����������������ԭ������ȥ
                            out = decoded.copy(Bitmap.Config.ARGB_8888, true);
                            decoded.recycle();
                        }
                        if (out == null) {
                            return;
                        }
                        try {
                            Bitmap old = (Bitmap) p.getResult();
                            if (old != null && old.getDensity() != 0) {
                                out.setDensity(old.getDensity());
                            }
                        } catch (Throwable ignored) {
                        }
                        p.setResult(out);
                        if (cfgInt("iconforcelog", 1) != 0) {
                            log("ICONFORCE pkg=" + pkg + " raw->theme " + out.getWidth()
                                    + "x" + out.getHeight());
                        }
                    } catch (Throwable t) {
                        log("ICONFORCE err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger.force theme icon");
        } catch (Throwable t) {
            log("ICONFORCE hook FAILED " + t);
        }
    }

    private static volatile Object FORCE_CTX;
    private static final java.util.HashMap<String, String> FORCE_PATH = new java.util.HashMap<>();

    /**
     * 主题包里这个包的官方图标路径：&lt;VivoTheme.getThemePath()&gt;/icons/&lt;pkg&gt;.png
     * ֻ����"·��/��������"��λͼÿ�������� ���� �������� recycle ����ֵ��
     */
    private static synchronized String themePackPath(Object irm, String pkg) {
        if (FORCE_PATH.containsKey(pkg)) {
            return FORCE_PATH.get(pkg);
        }
        String found = null;
        try {
            String base = null;
            try {
                if (irm != null) {
                    base = (String) XposedHelpers.getObjectField(irm, "mThemePtah");
                }
            } catch (Throwable ignored) {
            }
            if (base == null || base.isEmpty()) {
                Class<?> vt = XposedHelpers.findClass("com.vivo.content.VivoTheme",
                        LauncherAnimProbe.class.getClassLoader());
                base = (String) XposedHelpers.callStaticMethod(vt, "getThemePath");
            }
            if (base != null && !base.isEmpty()) {
                if (!base.endsWith("/")) {
                    base = base + "/";
                }
                File f = new File(base + "icons/" + pkg + ".png");
                if (!f.exists()) {
                    // framework 里 com.vivo.website.gdpr 也回退到 com.vivo.website.png
                    File f2 = new File(base + "icons/com.vivo.website.png");
                    if (f2.exists()) {
                        f = f2;
                    }
                }
                if (f.exists() && f.canRead()) {
                    found = f.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {
        }
        FORCE_PATH.put(pkg, found);
        return found;
    }

    /* ------------------------------------------------------------------
     * 泛化修法 iconforce2：在"判定出口"把 vivo 自己的重绘补回来（无包名名单）。
     *
     * 判定链（framework classes6.dex，已 smali 核对，见报告 §1）：
     *   IconRedrawManger.createIconBitmap(Context,Drawable,pkg,act,boolean,int)
     *     [914] isNeedRedraw(pkg,act)            // => isThemePackageIcon(pkg) 取反之类
     *     [918] if-eqz -> 971                    // false 走"不重绘"
     *     [965] redrawIcon(...)                  // true：mask + 留白（日历/文件管理走这里）
     *     [971..1016] drawableToBitmap(d,true) -> createScaledBitmap(mIconSize) 直接返回
     *   isThemePackageIcon(pkg) == true 的包（主题里有 icons/<pkg>.png 或
     *   reuseThemePath/icons/<pkg>.png）被当成"主题供图"，跳过重绘；
     *   但 launcher 取图链路没把那张 PNG 交给 createIconBitmap，于是应用自带满版图被
     *   直接拉到 240x240 → 直角、零留白、偏大（应用商店/平板管家/计算器/设置/一键锁屏/
     *   蓝心小V/vivo官网 就是这个状态；日历/文件管理 isNeedRedraw=true，正常）。
     *
     * ������������������������Բ����ֻ�� createIconBitmap ������һ��"��������"������
     *   ������"������"��֧��������λͼ������������������ 1px ���� 60% �� alpha>=250
     *   占比 >= iconforce2full，缺省 0.95），就用同一个入参 Drawable 调 framework 自己的
     *   redrawIcon(...) 覆盖结果 —— 与日历/文件管理完全同一条原生重绘路径。
     *   已经有留白的图标（QQ 等第三方、日历）bleed 很低，直接跳过，不会被误伤。
     * cfg：iconforce2=1 总开关（默认 0）；iconforce2keep 白名单（默认 com.tencent.mobileqq）；
     *      iconforce2full 阈值（默认 0.95）；iconforce2log（默认 1）。
     * ------------------------------------------------------------------ */
    private void hookIconForce2(final ClassLoader cl) {
        final Class<?> irm;
        try {
            irm = XposedHelpers.findClass("com.vivo.content.IconRedrawManger", cl);
        } catch (Throwable t) {
            log("ICONFORCE2 no IconRedrawManger " + t);
            return;
        }
        final float fullThr;
        try {
            fullThr = Float.parseFloat(cfgStr("iconforce2full", "0.95"));
        } catch (Throwable t) {
            return;
        }
        try {
            XposedBridge.hookAllMethods(irm, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!(p.getResult() instanceof Bitmap) || p.args.length < 4) {
                            return;
                        }
                        String pkg = p.args[2] instanceof String ? (String) p.args[2] : null;
                        String act = p.args[3] instanceof String ? (String) p.args[3] : null;
                        if (pkg == null || pkg.isEmpty()) {
                            return;
                        }
                        if (isPkgIn(cfgStr("iconforce2keep", "com.tencent.mobileqq"), pkg)) {
                            return;
                        }
                        Object need = XposedHelpers.callMethod(p.thisObject, "isNeedRedraw", pkg, act);
                        if (Boolean.TRUE.equals(need)) {
                            // ԭ��������������/��������������������ԭ��
                            return;
                        }
                        if (Boolean.TRUE.equals(XposedHelpers.callMethod(p.thisObject, "initFailed"))) {
                            return;
                        }
                        Bitmap out = (Bitmap) p.getResult();
                        float bleed = bleedScore(out);
                        if (bleed < fullThr) {
                            if (cfgInt("iconforce2log", 1) != 0 && F2_SEEN.add(pkg)) {
                                log("ICONFORCE2 skip " + pkg + " bleed=" + bleed);
                            }
                            return;
                        }
                        Drawable src = null;
                        for (Object a : p.args) {
                            if (a instanceof Drawable) {
                                src = (Drawable) a;
                                break;
                            }
                        }
                        if (src == null) {
                            return;
                        }
                        int size = 0;
                        try {
                            size = XposedHelpers.getIntField(p.thisObject, "mIconSize");
                        } catch (Throwable ignored) {
                        }
                        if (size <= 0) {
                            size = 240;
                        }
                        Object r = XposedHelpers.callMethod(p.thisObject, "redrawIcon",
                                src, pkg, act, false, size);
                        if (!(r instanceof Bitmap)) {
                            log("ICONFORCE2 redraw null " + pkg);
                            return;
                        }
                        Bitmap rb = (Bitmap) r;
                        if (rb == out) {
                            return;
                        }
                        try {
                            if (out.getDensity() != 0) {
                                rb.setDensity(out.getDensity());
                            }
                        } catch (Throwable ignored) {
                        }
                        p.setResult(rb);
                        if (cfgInt("iconforce2log", 1) != 0) {
                            log("ICONFORCE2 pkg=" + pkg + " bleed=" + bleed + " native-redraw -> "
                                    + rb.getWidth() + "x" + rb.getHeight()
                                    + " bleedAfter=" + bleedScore(rb));
                        }
                    } catch (Throwable t) {
                        log("ICONFORCE2 err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger.createIconBitmap(force2 native redraw)");
        } catch (Throwable t) {
            log("ICONFORCE2 hook FAILED " + t);
        }
    }

    private static final java.util.HashSet<String> F2_SEEN = new java.util.HashSet<>();

    /** iconforce2 需要落盘日志的宿主进程（其余进程只走 logcat）。 */
    private static final java.util.HashSet<String> LOG_PKGS_F2 = new java.util.HashSet<>(
            java.util.Arrays.asList("com.bbk.launcher2", "com.android.settings",
                    "com.vivo.settings", "com.android.systemui"));

    /**
     * ��������������ȡ���� 1px ��"���� 60% ��"������Բ������alpha>=250 ��ռ����
     * 四边取最小值。满版图标 ~1.0；240 里内容 198（留白 21px）的瓦片 ~0.0。
     */
    private static float bleedScore(Bitmap b) {
        if (b == null) {
            return 0f;
        }
        int w = b.getWidth();
        int h = b.getHeight();
        if (w < 16 || h < 16) {
            return 1f;
        }
        int[] px;
        try {
            px = new int[w * h];
            b.getPixels(px, 0, w, 0, 0, w, h);
        } catch (Throwable t) {
            return 0f;
        }
        int x0 = (int) (w * 0.2f), x1 = (int) (w * 0.8f);
        int y0 = (int) (h * 0.2f), y1 = (int) (h * 0.8f);
        float worst = 1f;
        for (int y : new int[]{0, h - 1}) {
            int op = 0, tot = 0;
            int row = y * w;
            for (int x = x0; x < x1; x++) {
                tot++;
                if (((px[row + x] >>> 24) & 0xff) >= 250) {
                    op++;
                }
            }
            if (tot > 0) {
                worst = Math.min(worst, (float) op / tot);
            }
        }
        for (int x : new int[]{0, w - 1}) {
            int op = 0, tot = 0;
            for (int y = y0; y < y1; y++) {
                tot++;
                if (((px[y * w + x] >>> 24) & 0xff) >= 250) {
                    op++;
                }
            }
            if (tot > 0) {
                worst = Math.min(worst, (float) op / tot);
            }
        }
        return worst;
    }

    /**
     * 修法 iconneed（cfg iconneed=1 总开关，默认 0；iconneedlog=1 额外打印命中路径/一次性 dump）：
     *
     * 目标：把 framework 的判定和 launcher aar 侧对齐成同一条规则 ——
     * "ֻ������Ŀ¼�������� icons/&lt;pkg&gt;.png����������������"��
     *
     * framework（com.vivo.content.IconRedrawManger，见 framework.jar smali）：
     *   isNeedRedraw(pkg, act) -> isThemePackageIcon(pkg)
     *   isThemePackageIcon 用 getPackageIconFile(null, pkg, mThemePtah) + VivoTheme.getReuseThemePath()
     *   ������������"����������"���� createIconBitmap ����"������ͼ"������֧ʱ������ȥ��������
     *   PNG，而是 drawableToBitmap(调用方传进来的 drawable, true) 拉满 mIconSize 返回。
     *   ����"����/·������ͼ + ������������ App ����ͼ" => ֱ��������ͼ��
     *
     * launcher aar（com.example.iconredrawmanager.IconRedrawManager）：
     *   isThemePackageIconRedraw(pkg, isRedrawThirdApp) 同样查 &lt;themePath&gt;icons/&lt;pkg&gt;.png，
     *   但它的 createIconBitmap 是自己把这张 PNG 取出来当结果，所以"有图才跳过"是自洽的。
     *
     * 这里不重画任何东西：命中"判定为真"时先按 aar 的查找顺序确认 PNG 真的存在
     * （mThemePtah、VivoTheme.getReuseThemePath(mThemePtah)、VivoTheme.getThemePath()、
     * 以及兜底 /data/bbkcore/theme/），任一命中就保持原结果；全都不存在则把结果改成 false，
     * framework 自己走 redrawIcon()（原生 mask + 留白 + 圆角）。
     */
    private void hookIconNeed(final ClassLoader cl) {
        final Class<?> irm;
        try {
            irm = XposedHelpers.findClass("com.vivo.content.IconRedrawManger", cl);
        } catch (Throwable t) {
            log("ICONNEED no IconRedrawManger " + t);
            return;
        }
        final Class<?> vt;
        try {
            vt = XposedHelpers.findClass("com.vivo.content.VivoTheme", cl);
        } catch (Throwable t) {
            log("ICONNEED no VivoTheme " + t);
            return;
        }
        try {
            XposedBridge.hookAllMethods(irm, "isThemePackageIcon", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (cfgInt("iconneed", 1) != 1) {
                            return;
                        }
                        Object r = p.getResult();
                        if (!(r instanceof Boolean) || !((Boolean) r)) {
                            return;
                        }
                        String pkg = (p.args.length > 0 && p.args[0] instanceof String)
                                ? (String) p.args[0] : null;
                        if (pkg == null || pkg.isEmpty()) {
                            return;
                        }
                        if (IN_NEED_DUMPED.get()) {
                            needDumpOnce(p.thisObject, vt);
                        }
                        String hit = themeIconPathHit(p.thisObject, vt, pkg);
                        if (hit != null) {
                            if (cfgInt("iconneedlog", 0) == 1) {
                                log("ICONNEED keep " + pkg + " <- " + hit);
                            }
                            return;
                        }
                        if (!iconNeedScope(pkg) && cfgInt("iconneedall", 0) != 1) {
                            return;   // 不在白名单/硬 keep 里：原生结论不动
                        }
                        p.setResult(Boolean.FALSE);
                        if (IN_NEED_COUNT.incrementAndGet() <= 60) {
                            log("ICONNEED flip " + pkg + " noThemePng themePath="
                                    + fieldOf(p.thisObject, "mThemePtah")
                                    + " style=" + themeStyleIndex(p.thisObject)
                                    + " => isThemePackageIcon=false");
                        }
                    } catch (Throwable t) {
                        log("ICONNEED hook err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger.isThemePackageIcon(iconneed)");
        } catch (Throwable t) {
            log("ICONNEED hook isThemePackageIcon FAILED " + t);
        }
        // 1b) 复现开关（cfg iconneedsim=1，默认 0，只用于验证）：
        //     把 mIconsNeedRedraw 压成 false，等价于"主题 description 没声明 iconsneedredraw"那种
        //     ״̬����ԭ��������"������ͼ"��������������ֱ���� App ԭͼ��ֱ����������
        try {
            XposedBridge.hookAllMethods(irm, "isNeedRedraw", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (cfgInt("iconneed", 0) != 1 || cfgInt("iconneedsim", 0) != 1) {
                            return;
                        }
                        if (IN_NEED_SIM.compareAndSet(true, false)) {
                            XposedHelpers.setBooleanField(p.thisObject, "mIconsNeedRedraw", false);
                            log("ICONNEED sim mIconsNeedRedraw=false (复现跳过重绘)");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("ICONNEED hook isNeedRedraw FAILED " + t);
        }
        // 2) 让"跳过重绘"这条分支真的用上主题图（cfg iconneedapply=1，默认 0）。
        //    framework 命中"主题供图"时并不加载 icons/<pkg>.png，而是把调用方给的 drawable
        //    拉满 240 返回 —— 于是"判定说有图"和"画出来不是那张图"不一致，桌面就成了直角满版。
        //    ����ֻ��ԭ������=���������������������������� PNG ��������ʱ����������������
        //    PNG（240x240，按原生 mIconSize 1:1 放，不做任何缩放主计算/圆角/mask）。
        try {
            XposedBridge.hookAllMethods(irm, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (cfgInt("iconneed", 0) != 1 || cfgInt("iconneedapply", 0) != 1) {
                            return;
                        }
                        Object r = p.getResult();
                        if (!(r instanceof Bitmap)) {
                            return;
                        }
                        Bitmap out = (Bitmap) r;
                        if (out.isRecycled() || out.getWidth() <= 0) {
                            return;
                        }
                        String pkg = null;
                        if (p.args.length > 2 && p.args[2] instanceof String) {
                            pkg = (String) p.args[2];
                        }
                        if (pkg == null || pkg.isEmpty() || "null".equals(pkg)) {
                            return;
                        }
                        String act = (p.args.length > 3 && p.args[3] instanceof String)
                                ? (String) p.args[3] : "";
                        // ����"����������������û������ PNG"����û����ֱ������������ԭͼ/ԭ����������
                        String hit = themeIconPathHit(p.thisObject, vt, pkg);
                        if (cfgInt("iconneedlog", 0) == 1 && IN_NEED_CIB.incrementAndGet() <= 80) {
                            log("ICONNEED cib pkg=" + pkg + " act=" + act
                                    + " out=" + out.getWidth() + "x" + out.getHeight()
                                    + " bleed=" + bleedScore(out) + " hit=" + hit);
                        }
                        if (hit == null) {
                            return;
                        }
                        // 精确判据：原生 isNeedRedraw==false 才是"跳过重绘"这条分支。
                        Object need;
                        try {
                            need = XposedHelpers.callMethod(p.thisObject, "isNeedRedraw", pkg, act);
                        } catch (Throwable t) {
                            return;
                        }
                        if (!(need instanceof Boolean) || ((Boolean) need)) {
                            return; // 原生已经重绘（mask+留白+圆角），不动
                        }
                        Bitmap theme = themeIconBitmap(hit, out.getWidth(), out.getHeight());
                        if (theme == null) {
                            return;
                        }
                        p.setResult(theme);
                        if (IN_NEED_APPLY.incrementAndGet() <= 60) {
                            log("ICONNEED apply " + pkg + " skip-redraw " + out.getWidth() + "x"
                                    + out.getHeight() + " bleed=" + bleedScore(out)
                                    + " -> theme png " + hit);
                        }
                    } catch (Throwable t) {
                        log("ICONNEED apply err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger.createIconBitmap(iconneed-apply)");
        } catch (Throwable t) {
            log("ICONNEED hook createIconBitmap FAILED " + t);
        }
        // 3) 核心补丁（cfg iconneed=1，默认 0）：把 isNeedRedraw 的 false 改回 true。
        //    设置/最近任务/拖拽 这几处宿主进程里 mIconsNeedRedraw 往往是 false，于是
        //    isThemePackageIcon(pkg)==true（主题目录里"有图"）就直接 return false ⇒ 图标走
        //    drawableToBitmap 拉满 240（原图满版、QQ 变秃顶企鹅）。而主题 PNG 只存在于
        //    /data/bbkcore/download/style/<N>/icons（launcher aar 用），framework 根本不读它。
        //    所以"数据主题里没有这张 PNG"时，把结论改回 true ⇒ 走原生 redrawIcon()（mask+留白+圆角），
        //    和桌面图标同一套几何；有 PNG 时保持原生结论并由 iconneedapply 换成那张 PNG。
        try {
            XposedBridge.hookAllMethods(irm, "isNeedRedraw", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (cfgInt("iconneed", 0) != 1) {
                            return;
                        }
                        Object r = p.getResult();
                        String pkg = (p.args.length > 0 && p.args[0] instanceof String)
                                ? (String) p.args[0] : null;
                        if (cfgInt("iconneedlog", 0) == 1 && IN_NEED_NR.incrementAndGet() <= 60) {
                            log("ICONNEED nr " + pkg + " -> " + r);
                        }
                        if (!(r instanceof Boolean) || ((Boolean) r)) {
                            return;   // ԭ������Ҫ����������
                        }
                        if (pkg == null || pkg.isEmpty()) {
                            return;
                        }
                        if (!iconNeedScope(pkg) && cfgInt("iconneedall", 0) != 1) {
                            return;
                        }
                        String hit = themeIconPathHit(p.thisObject, vt, pkg);
                        if (hit != null) {
                            if (cfgInt("iconneedlog", 0) == 1) {
                                log("ICONNEED need keep " + pkg + " <- " + hit);
                            }
                            return;
                        }
                        p.setResult(Boolean.TRUE);
                        if (IN_NEED_FLIP.incrementAndGet() <= 60) {
                            log("ICONNEED need flip " + pkg + " noThemePng style="
                                    + themeStyleIndex(p.thisObject)
                                    + " themePath=" + fieldOf(p.thisObject, "mThemePtah")
                                    + " => isNeedRedraw=true (native redrawIcon)");
                        }
                    } catch (Throwable t) {
                        log("ICONNEED need err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger.isNeedRedraw(iconneed-flip)");
        } catch (Throwable t) {
            log("ICONNEED hook isNeedRedraw(flip) FAILED " + t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger IN_VIEW_DBG =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /** 排查用（cfg iconneedview=1，默认 0）：看设置/最近任务列表的图标到底由谁塞进 ImageView。 */
    // ===================== floating-layer (long-press / drag) icon =====================
    //
    // Where the overlay bitmap comes from (smali evidence, BBKLauncher2.apk):
    //   com.bbk.launcher2.ui.dragndrop.h  == launcher3's DragPreviewProvider (only impl of
    //   launcherCommon.ui.dragndrop.j), instantiated by the DragController factory
    //   (ui.dragndrop.e.l(View)/p(View,Z)) and by every long-press/drag site.
    //     h.a(Canvas,boolean)  -> h.b(canvas, z, false)          (touch drag: z2=false)
    //     h.b(Canvas,boolean,boolean)                            (mouse hover: z2=true)
    //     h.e(Canvas)          -> this.b.draw(canvas)            (plain full-view bitmap)
    //   h.b() sizes the bitmap (view w/h, or cell w/h for a plain ItemIcon, + d outline) and
    //   then calls h.f(canvas,z,z2) which draws the ICON DRAWABLE ALONE at its own bounds
    //   (path A) instead of letting the icon view draw itself (path B = view.draw()).
    //   path B is only taken when zG turns false, which for pk.a.P()==true (tablet) happens
    //   only in the z2 (hover) case -- so real touch drag/long-press always ends up in path A.
    //
    // Fix (no self-made scaling/rounding): after the original bitmap is produced, clear it and
    // let the icon VIEW draw itself into it, at exactly the geometry native path B already uses
    // (translate(d/2 + cellWidthComp, d/2) + clip to the view rect). The pixels are then, by
    // construction, the pixels of the static desktop icon.
    private static final java.util.concurrent.atomic.AtomicInteger DRAG_FIX_N =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger DRAG_LOG_N =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final Map<Bitmap, Boolean> DRAG_DONE = new HashMap<>();

    private void hookDragIcon(final ClassLoader cl) {
        final Class<?> dpp;
        try {
            dpp = XposedHelpers.findClass("com.bbk.launcher2.ui.dragndrop.h", cl);
        } catch (Throwable t) {
            log("DRAGICON no DragPreviewProvider " + t);
            return;
        }
        final XC_MethodHook hk = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                try {
                    boolean fix = cfgInt("dragicon", 0) == 1;
                    boolean dbg = cfgInt("dragiconlog", 0) == 1;
                    if (!fix && !dbg) {
                        return;
                    }
                    Object r = p.getResult();
                    if (!(r instanceof Bitmap)) {
                        return;
                    }
                    Bitmap out = (Bitmap) r;
                    if (out.isRecycled() || out.getWidth() <= 0 || out.getHeight() <= 0) {
                        return;
                    }
                    Object vw = fieldOf(p.thisObject, "b");
                    if (!(vw instanceof View)) {
                        return;
                    }
                    View v = (View) vw;
                    if (dbg) {
                        dragDiag(p, v, out);
                    }
                    if (!fix) {
                        return;
                    }
                    if (!dragIsIconView(v)) {
                        if (dbg && DRAG_LOG_N.get() <= 60) {
                            log("DRAGICON skip non-icon view " + v.getClass().getName());
                        }
                        return;
                    }
                    synchronized (DRAG_DONE) {
                        if (DRAG_DONE.containsKey(out)) {
                            return;      // h.a() delegates to h.b(): fix once per bitmap
                        }
                        if (DRAG_DONE.size() > 64) {
                            DRAG_DONE.clear();
                        }
                        DRAG_DONE.put(out, Boolean.TRUE);
                    }
                    dragRedraw(out, p.thisObject, v);
                    if (DRAG_FIX_N.incrementAndGet() <= 30) {
                        log("DRAGICON fixed #" + DRAG_FIX_N.get() + " view="
                                + v.getClass().getName() + " bmp=" + out.getWidth() + "x" + out.getHeight()
                                + " bleed=" + bleedScore(out));
                    }
                } catch (Throwable t) {
                    log("DRAGICON err " + t);
                }
            }
        };
        for (String m : new String[]{"a", "b", "e"}) {
            try {
                XposedBridge.hookAllMethods(dpp, m, hk);
                log("hooked DragPreviewProvider." + m + "(dragicon)");
            } catch (Throwable t) {
                log("DRAGICON hook " + m + " FAILED " + t);
            }
        }
    }

    private static boolean dragIsA(Object o, ClassLoader cl, String cn) {
        try {
            return XposedHelpers.findClass(cn, cl).isInstance(o);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Only icon-ish views are re-rendered. Widgets / stack widgets / quick cards keep the native
     * bitmap untouched (native path A knows how to draw their preview; view.draw() would not).
     */
    private static boolean dragIsIconView(View v) {
        ClassLoader cl = v.getClass().getClassLoader();
        for (String cn : DRAG_ICON_CLASSES) {
            if (dragIsA(v, cl, cn)) {
                return true;
            }
        }
        return false;
    }

    private static final String[] DRAG_ICON_CLASSES = {
            "com.bbk.launcher2.launcherIcon.ui.icon.ItemIcon",
            "com.bbk.launcher2.launcherIcon.ui.icon.ComponentIcon",
            "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon",
            "com.bbk.launcher2.exploredesktop.ui.icon.SquareIcon",
            "com.bbk.launcher2.ui.icon.ShortcutIcon",
            "com.bbk.launcher2.ui.icon.AllAppIcon",
            "com.bbk.launcher2.ui.folder.FolderIcon",
            "com.bbk.launcher2.ui.originfolder.OriginFolderIcon",
    };

    /** Redraw the produced overlay bitmap with the icon view's own drawing (native path B geometry). */
    private static void dragRedraw(Bitmap out, Object prov, View v) {
        if (v.getWidth() <= 0 || v.getHeight() <= 0) {
            return;
        }
        int d = 0;
        try {
            d = XposedHelpers.getIntField(prov, "d");
        } catch (Throwable ignored) {
        }
        int comp = 0;
        try {
            ClassLoader cl = v.getClass().getClassLoader();
            boolean iconLike = dragIsA(v, cl, "com.bbk.launcher2.launcherIcon.ui.icon.ItemIcon");
            boolean noComp = dragIsA(v, cl, "com.bbk.launcher2.launcherIcon.ui.icon.ComponentIcon")
                    || dragIsA(v, cl, "com.bbk.launcher2.exploredesktop.ui.icon.MorphItemIcon")
                    || !iconLike;
            if (!noComp) {
                int cellW = 0;
                try {
                    Class<?> em = XposedHelpers.findClass(
                            "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain", cl);
                    Object mgr = XposedHelpers.callStaticMethod(em, "D4");
                    cellW = (Integer) XposedHelpers.callMethod(mgr, "getCellWidth");
                } catch (Throwable ignored) {
                }
                comp = (cellW - v.getWidth()) / 2;
            }
        } catch (Throwable ignored) {
        }
        android.widget.TextView tv = (v instanceof android.widget.TextView)
                ? (android.widget.TextView) v : null;
        android.content.res.ColorStateList tc = tv != null ? tv.getTextColors() : null;
        boolean pressed = v.isPressed();
        Canvas c = new Canvas(out);
        c.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
        int st = c.save();
        try {
            v.setPressed(false);            // native path A/B drops the pressed tint
            boolean mode2 = cfgInt("dragiconmode", 2) == 2;
            Drawable only = mode2 ? firstIconDrawable(tv) : null;
            if (only != null) {
                // mode 2 (fallback): keep native "icon only" look, but drop the extra
                // (viewW - intrinsicW)/2 shift that native path A adds on top of the
                // drawable's own bounds (h.java:306-309 vs the bounds used at :331).
                c.translate(d / 2f, d / 2f);
                only.draw(c);
            } else {
                c.translate(d / 2f + comp, d / 2f);
                c.clipRect(0, 0, v.getWidth(), v.getHeight());
                if (tv != null && tc != null) {
                    tv.setTextColor(tc.withAlpha(0));   // same as h.b(): label not part of the overlay
                }
                v.draw(c);
            }
        } catch (Throwable t) {
            log("DRAGICON redraw err " + t);
        } finally {
            try {
                if (tv != null && tc != null) {
                    tv.setTextColor(tc);
                }
                v.setPressed(pressed);
            } catch (Throwable ignored) {
            }
            c.restoreToCount(st);
        }
    }

    /** same lookup as native h.s(TextView): the first non-null compound drawable = the icon. */
    private static Drawable firstIconDrawable(android.widget.TextView tv) {
        if (tv == null) {
            return null;
        }
        try {
            for (Drawable t : tv.getCompoundDrawables()) {
                if (t != null) {
                    return t;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Offline diagnosis: dump what the overlay path actually produced (cfg dragiconlog=1). */
    private static void dragDiag(XC_MethodHook.MethodHookParam p, View v, Bitmap out) {
        int n = DRAG_LOG_N.incrementAndGet();
        if (n > 60) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        String pkg = "?";
        Drawable dr = null;
        try {
            if (v instanceof android.widget.TextView) {
                for (Drawable t : ((android.widget.TextView) v).getCompoundDrawables()) {
                    if (t != null) {
                        dr = t;
                        break;
                    }
                }
            }
            if (dr != null) {
                Rect b = new Rect();
                dr.copyBounds(b);
                sb.append(" dr=").append(dr.getClass().getSimpleName())
                        .append(" intr=").append(dr.getIntrinsicWidth()).append("x").append(dr.getIntrinsicHeight())
                        .append(" bounds=").append(b);
                if (dr instanceof android.graphics.drawable.BitmapDrawable) {
                    Bitmap bm = ((android.graphics.drawable.BitmapDrawable) dr).getBitmap();
                    if (bm != null) {
                        sb.append(" drBmp=").append(bm.getWidth()).append("x").append(bm.getHeight())
                                .append(" drBleed=").append(bleedScore(bm))
                                .append(" sameAsOut=").append(bm == out);
                    }
                }
            } else {
                sb.append(" dr=null");
            }
            Object info = XposedHelpers.callMethod(v, "getInfo");
            if (info != null) {
                Object cn = XposedHelpers.callMethod(info, "getComponentName");
                if (cn != null) {
                    pkg = ((android.content.ComponentName) cn).getPackageName();
                }
            }
        } catch (Throwable ignored) {
        }
        String tag = n + "_" + pkg + "_" + v.getClass().getSimpleName();
        StringBuilder cn = new StringBuilder();
        try {
            Class<?> em = XposedHelpers.findClass(
                    "com.bbk.launcher2.environment.LauncherEnvironmentManagerMain",
                    v.getClass().getClassLoader());
            Object mgr = XposedHelpers.callStaticMethod(em, "D4");
            cn.append(" cell=").append(XposedHelpers.callMethod(mgr, "getCellWidth"))
                    .append("x").append(XposedHelpers.callMethod(mgr, "getCellHeight"));
        } catch (Throwable ignored) {
        }
        log("DRAGICON diag#" + n + " m=" + p.method.getName() + " view=" + v.getClass().getName()
                + " vw=" + v.getWidth() + "x" + v.getHeight()
                + " scale=" + v.getScaleX() + "/" + v.getScaleY()
                + " pressed=" + v.isPressed()
                + " bmp=" + out.getWidth() + "x" + out.getHeight()
                + " bleed=" + bleedScore(out) + sb + cn);
        saveBitmap(out, "drag_" + tag);
        if (dr != null) {
            saveDrawable(dr, "dragdr_" + tag);
        }
    }

    // ================= recents (最近任务) card header icon =================
    //
    // The recents UI is the vivo QuickstepPlugin, i.e. com.vivo.recents.* INSIDE the
    // launcher process (see hookPluginProbe above), so this belongs to the launcher scope.
    //
    // Evidence (iconshots dumps, 2026-11-24):
    //   raw_com.vivo.ai.copilot.png   240x240 plate=240x240 margins=(0,0,0,0) -> the bitmap
    //       handed to the recents card is the RAW artwork, edge to edge (no inset, no mask).
    //   smart_out_蓝心小V.png          198x230 plate=140x140 rad~17 -> the desktop icon, which is
    //       the same artwork at iconsmartsize 0.707 inside a rounded plate.
    //   recents screenshot: plate = the whole icon view (79x79), art/plate 0.75 == raw 0.738
    //       (= "满版/无留白"), while the desktop tile is 140/198 = 0.707 (= the accepted look).
    //
    // So the fix is NOT a new scale factor: re-apply the numbers the desktop path already uses
    // (iconsmartsize / iconsmartradius, identical to smartIcon) to the bitmap the recents view
    // receives. cfg recicon=1 turns it on (default 1 = on), recicon=0 turns it off,
    // reciconlog=1 logs what it saw.
    private static final java.util.Map<Bitmap, Bitmap> REC_CACHE = new java.util.WeakHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger REC_N =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger REC_LOG =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger REC_LOG2 =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private void hookRecentsIcon(final ClassLoader cl) {
        final boolean recFix = cfgInt("recicon", 1) == 1;
        // 1) framework android.app.TaskDescription#getIcon -- the task-icon exit used by the
        //    recents plugin. Hooking it covers every consumer that asks the framework.
        try {
            Class<?> td = XposedHelpers.findClass("android.app.TaskDescription", cl);
            int n = 0;
            for (java.lang.reflect.Method m : td.getDeclaredMethods()) {
                if (!"getIcon".equals(m.getName()) || m.getParameterTypes().length != 0) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Object r = p.getResult();
                            if (!(r instanceof Bitmap)) {
                                return;
                            }
                            Bitmap b = (Bitmap) r;
                            if (cfgInt("reciconlog", 0) == 1 && REC_N.get() <= 40) {
                                log("RECICON TaskDescription.getIcon " + b.getWidth() + "x"
                                        + b.getHeight() + " bleed=" + bleedScore(b));
                            }
                            Bitmap w = recFix ? recentsIconInset(b) : null;
                            if (w != null) {
                                p.setResult(w);
                            }
                        } catch (Throwable t) {
                            log("RECICON getIcon err " + t);
                        }
                    }
                });
                n++;
            }
            log("hooked TaskDescription.getIcon x" + n + "(recicon)");
        } catch (Throwable t) {
            log("RECICON no TaskDescription " + t);
        }
        // 2) belt and braces: the recents views themselves, recognised by the caller stack, in
        //    case the plugin feeds them a bitmap that never went through TaskDescription.
        try {
            Class<?> iv = XposedHelpers.findClass("android.widget.ImageView", cl);
            XC_MethodHook hk = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object a0 = p.args.length > 0 ? p.args[0] : null;
                        Bitmap b = null;
                        if (a0 instanceof Bitmap) {
                            b = (Bitmap) a0;
                        } else if (a0 instanceof android.graphics.drawable.BitmapDrawable) {
                            b = ((android.graphics.drawable.BitmapDrawable) a0).getBitmap();
                        }
                        if (b == null || b.isRecycled()) {
                            return;
                        }
                        if (cfgInt("reciconlog", 0) == 1 && REC_LOG.getAndIncrement() < 300) {
                            log("RECVIEW " + p.method.getName() + " " + b.getWidth() + "x"
                                    + b.getHeight() + " bleed=" + bleedScore(b)
                                    + " view=" + ((View) p.thisObject).getClass().getName()
                                    + " parents=" + parentChain((View) p.thisObject, 3)
                                    + " stack=" + stackTop(16));
                        }
                        if (b.getWidth() != b.getHeight() || b.getWidth() < 32 || b.getWidth() > 400) {
                            return;
                        }
                        if (bleedScore(b) < 0.9f) {
                            return;             // already inset -> nothing to do
                        }
                        if (!recFix) {
                            return;                 // diagnostic only
                        }
                        if (!recentsCaller()) {
                            return;
                        }
                        Bitmap w = recentsIconInset(b);
                        if (w == null) {
                            return;
                        }
                        if (a0 instanceof Bitmap) {
                            p.args[0] = w;
                        } else {
                            p.args[0] = new android.graphics.drawable.BitmapDrawable(
                                    ((View) p.thisObject).getResources(), w);
                        }
                        if (REC_N.incrementAndGet() <= 20) {
                            log("RECICON wrapped ImageView." + p.method.getName() + " src="
                                    + b.getWidth() + " bleed=" + bleedScore(b) + " -> " + w.getWidth());
                        }
                    } catch (Throwable t) {
                        log("RECICON view err " + t);
                    }
                }
            };
            XposedBridge.hookAllMethods(iv, "setImageDrawable", hk);
            XposedBridge.hookAllMethods(iv, "setImageBitmap", hk);
            log("hooked ImageView.setImageDrawable/Bitmap(recicon)");
        } catch (Throwable t) {
            log("RECICON no ImageView " + t);
        }
        // 3) the real recents header icon on this build: a PLAIN android.view.View whose
        //    BACKGROUND is the app icon (uiautomator dump: "android.view.View [245,444][340,539]
        //    95x95" right next to the card title). Neither ImageView nor TaskDescription sees it,
        //    so hook the background setter and only touch a plain View carrying a full-bleed
        //    square bitmap.
        try {
            final Class<?> vcls = XposedHelpers.findClass("android.view.View", cl);
            XC_MethodHook bgh = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object a0 = p.args.length > 0 ? p.args[0] : null;
                        if (!(a0 instanceof Drawable)) {
                            return;
                        }
                        boolean plain = p.thisObject.getClass() == vcls;
                        if (!plain) {
                            return;
                        }
                        Bitmap b = drawableBitmap((Drawable) a0);
                        if (b == null || b.isRecycled()) {
                            return;
                        }
                        if (cfgInt("reciconlog", 0) == 1
                                && b.getWidth() == b.getHeight()
                                && b.getWidth() >= 40 && b.getWidth() <= 300
                                && bleedScore(b) >= 0.9f && REC_LOG2.getAndIncrement() < 60) {
                            log("RECBG " + p.method.getName() + " " + b.getWidth() + "x" + b.getHeight()
                                    + " bleed=" + bleedScore(b) + " dr="
                                    + a0.getClass().getName()
                                    + " stack=" + stackTop(16));
                        }
                        if (!recFix) {
                            return;
                        }
                        if (b.getWidth() != b.getHeight() || b.getWidth() < 32 || b.getWidth() > 400) {
                            return;
                        }
                        if (bleedScore(b) < 0.9f) {
                            return;
                        }
                        Bitmap w = recentsIconInset(b);
                        if (w == null) {
                            return;
                        }
                        p.args[0] = new android.graphics.drawable.BitmapDrawable(
                                ((View) p.thisObject).getResources(), w);
                        if (REC_N.incrementAndGet() <= 20) {
                            log("RECBG wrapped " + p.method.getName() + " src=" + b.getWidth()
                                    + " -> " + w.getWidth());
                        }
                    } catch (Throwable t) {
                        log("RECBG err " + t);
                    }
                }
            };
            XposedBridge.hookAllMethods(vcls, "setBackground", bgh);
            XposedBridge.hookAllMethods(vcls, "setBackgroundDrawable", bgh);
            log("hooked View.setBackground(recicon)");
        } catch (Throwable t) {
            log("RECICON no View.setBackground " + t);
        }
    }

    /** the backing bitmap of a drawable (renders non-bitmap drawables at their intrinsic size). */
    private static Bitmap drawableBitmap(Drawable d) {
        try {
            if (d instanceof android.graphics.drawable.BitmapDrawable) {
                return ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            }
            int iw = d.getIntrinsicWidth(), ih = d.getIntrinsicHeight();
            if (iw <= 0 || ih <= 0 || iw > 400 || ih > 400) {
                return null;
            }
            Bitmap b = Bitmap.createBitmap(iw, ih, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            Rect old = new Rect();
            d.copyBounds(old);
            d.setBounds(0, 0, iw, ih);
            d.draw(c);
            d.setBounds(old);
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** true when the call comes out of the recents/multitask UI. */
    private static boolean recentsCaller() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        int n = 0;
        for (StackTraceElement e : st) {
            if (++n > 16) {
                break;
            }
            String c = e.getClassName();
            if (c.startsWith("com.vivo.recents.") || c.contains(".recents.")
                    || c.contains("TaskView") || c.contains("MultiTask") || c.contains("multitask")
                    || c.contains("Quickstep")) {
                return true;
            }
        }
        return false;
    }

    private static String stackTop(int max) {
        StringBuilder sb = new StringBuilder();
        StackTraceElement[] st = new Throwable().getStackTrace();
        int n = 0;
        for (StackTraceElement e : st) {
            if (++n > max + 1) {
                break;
            }
            if (n <= 1) {
                continue;
            }
            sb.append(e.getClassName()).append('.').append(e.getMethodName())
                    .append(':').append(e.getLineNumber()).append(" | ");
        }
        return sb.toString();
    }

    private static String parentChain(View v, int depth) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            if (v == null) {
                break;
            }
            android.view.ViewParent p = v.getParent();
            if (!(p instanceof View)) {
                sb.append(p == null ? "null" : p.getClass().getName()).append(" < ");
                break;
            }
            v = (View) p;
            sb.append(v.getClass().getName());
            if (v.getId() != View.NO_ID) {
                try {
                    sb.append('#').append(v.getResources().getResourceEntryName(v.getId()));
                } catch (Throwable ignored) {
                }
            }
            sb.append(" < ");
        }
        return sb.toString();
    }

    /**
     * Re-apply the desktop geometry (iconsmartsize / iconsmartradius, the same keys smartIcon
     * reads) to a full-bleed task-icon bitmap. Returns null when there is nothing to do.
     */
    private static Bitmap recentsIconInset(Bitmap src) {
        try {
            if (src == null || src.isRecycled()) {
                return null;
            }
            int w = src.getWidth(), h = src.getHeight();
            if (w != h || w < 32 || w > 400) {
                return null;
            }
            synchronized (REC_CACHE) {
                Bitmap got = REC_CACHE.get(src);
                if (got != null) {
                    return got;
                }
            }
            if (bleedScore(src) < 0.9f) {
                return null;
            }
            float sizeF = 0.707f, radius = 0.22f;
            try {
                String s = cfg().get("iconsmartsize");
                if (s != null && !s.trim().isEmpty()) {
                    sizeF = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            try {
                String s = cfg().get("iconsmartradius");
                if (s != null && !s.trim().isEmpty()) {
                    radius = Float.parseFloat(s.trim());
                }
            } catch (Throwable ignored) {
            }
            if (sizeF < 0.4f || sizeF > 1f) {
                sizeF = 0.707f;
            }
            if (radius < 0f || radius > 0.5f) {
                radius = 0.22f;
            }
            int side = w;
            Bitmap out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            int box = Math.round(side * sizeF);
            int bx = (side - box) / 2, by = (side - box) / 2;
            android.graphics.Path path = new android.graphics.Path();
            float rr = radius * box;
            path.addRoundRect(new android.graphics.RectF(bx, by, bx + box, by + box),
                    rr, rr, android.graphics.Path.Direction.CW);
            int sc = c.save();
            c.clipPath(path);
            c.drawBitmap(src, new Rect(0, 0, w, h), new Rect(bx, by, bx + box, by + box),
                    new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
            c.restoreToCount(sc);
            synchronized (REC_CACHE) {
                if (REC_CACHE.size() > 64) {
                    REC_CACHE.clear();
                }
                REC_CACHE.put(src, out);
            }
            if (REC_N.incrementAndGet() <= 20) {
                log("RECICON inset " + w + " -> box=" + box + " rad=" + Math.round(rr));
            }
            return out;
        } catch (Throwable t) {
            log("RECICON inset err " + t);
            return null;
        }
    }

    private void hookIconViewDbg(final ClassLoader cl) {
        try {
            Class<?> iv = XposedHelpers.findClass("android.widget.ImageView", cl);
            XposedBridge.hookAllMethods(iv, "setImageDrawable", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (IN_VIEW_DBG.incrementAndGet() > 200) {
                            return;
                        }
                        Object d = p.args.length > 0 ? p.args[0] : null;
                        String info = "null";
                        if (d instanceof Drawable) {
                            Drawable dr = (Drawable) d;
                            info = dr.getClass().getName() + " intr="
                                    + dr.getIntrinsicWidth() + "x" + dr.getIntrinsicHeight();
                        }
                        log("ICONVIEW setImageDrawable " + info);
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("hooked ImageView.setImageDrawable(iconneedview)");
        } catch (Throwable t) {
            log("hookIconViewDbg FAILED " + t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger IN_NEED_FLIP =
            new java.util.concurrent.atomic.AtomicInteger(0);    private static final java.util.concurrent.atomic.AtomicInteger IN_NEED_CIB =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicInteger IN_NEED_NR =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private static final java.util.concurrent.atomic.AtomicInteger IN_NEED_APPLY =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean IN_NEED_SIM =
            new java.util.concurrent.atomic.AtomicBoolean(true);
    private static final Map<String, Bitmap> IN_NEED_PNG_CACHE = new HashMap<>();

    /** 主题 PNG 就是 240x240 成品瓦片：解码后按原生 mIconSize 放，不做任何几何再加工。 */
    private static Bitmap themeIconBitmap(String path, int w, int h) {
        String key = path + "@" + w + "x" + h;
        synchronized (IN_NEED_PNG_CACHE) {
            Bitmap c = IN_NEED_PNG_CACHE.get(key);
            if (c != null && !c.isRecycled()) {
                return c;
            }
        }
        try {
            Bitmap d = android.graphics.BitmapFactory.decodeFile(path);
            if (d == null || d.getWidth() <= 0) {
                return null;
            }
            Bitmap t = d;
            if (d.getWidth() != w || d.getHeight() != h) {
                t = Bitmap.createScaledBitmap(d, w, h, true);
            }
            synchronized (IN_NEED_PNG_CACHE) {
                IN_NEED_PNG_CACHE.put(key, t);
            }
            return t;
        } catch (Throwable t) {
            return null;
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger IN_NEED_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final java.util.concurrent.atomic.AtomicBoolean IN_NEED_DUMPED =
            new java.util.concurrent.atomic.AtomicBoolean(true);

    /**
     * iconneed 的白名单（cfg iconneedpkgs 可覆盖）：设置>应用管理、最近任务、拖拽 这几处的关键包，
     * 外加 2026-11-24 补的 com.vivo.easyshare(互传) / com.android.bbkmusic(音乐)。
     * 后两个在开放档（style=4）会被 framework 判成 isThemePackageIcon=true（而主题目录里并没有
     * icons/&lt;pkg&gt;.png），于是 isNeedRedraw()=false ⇒ 跳过重绘，直接拿 App 原图拉满 240，板面 134px
     * 里内容占 94%/77% ⇒ 「填充过度」。放进名单后走 framework 自己的 redrawIcon()，内容 70%/58%，
     * 与中等/圆润档一致，不改任何缩放参数。
     */
    private static final String IN_PKGS_DEFAULT =
            "com.bbk.appstore,com.iqoo.secure,com.android.bbkcalculator,com.android.settings,"
                    + "com.android.bbk.lockscreen3,com.vivo.ai.copilot,com.vivo.space,"
                    + "com.vivo.easyshare,com.android.bbkmusic";
    /** 硬 keep（cfg iconneedkeep 可覆盖）：这三处/桌面上绝不能变差的包，走同一条判定规则。 */
    private static final String IN_PKGS_KEEP_DEFAULT =
            "com.tencent.mobileqq,com.bbk.calendar,com.android.filemanager,com.android.systemui";

    private static boolean iconNeedScope(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        return isPkgIn(cfgStr("iconneedpkgs", IN_PKGS_DEFAULT), pkg)
                || isPkgIn(cfgStr("iconneedkeep", IN_PKGS_KEEP_DEFAULT), pkg);
    }

    private static final java.util.concurrent.atomic.AtomicInteger IN_STYLE_CACHE =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * 主题图标"档位" N：优先 settings global theme_icons_style_explore（launcher 内置 aar 用的就是它），
     * 其次 system 同名键，再其次 explorer_launcher_icons_radius_style，最后退回 framework 的 mStyleMode。
     * 返回 0 表示未知（此时只用那些不需要档位的目录）。
     */
    private static int themeStyleIndex(Object inst) {
        int c = IN_STYLE_CACHE.get();
        if (c > 0) {
            return c;
        }
        int idx = 0;
        for (String k : new String[]{"theme_icons_style_explore",
                "explorer_launcher_icons_radius_style"}) {
            int v = parseIntOr0(settingsStr("global", k));
            if (v <= 0) {
                v = parseIntOr0(settingsStr("system", k));
            }
            if (v > 0) {
                idx = v;
                break;
            }
        }
        if (idx <= 0) {
            Object sm = fieldOf(inst, "mStyleMode");
            if (sm instanceof Integer && ((Integer) sm) > 0) {
                idx = (Integer) sm;
            }
        }
        if (idx > 0) {
            IN_STYLE_CACHE.set(idx);
        }
        return idx;
    }

    private static int parseIntOr0(String s) {
        try {
            if (s == null || s.isEmpty() || "null".equals(s)) {
                return 0;
            }
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String settingsStr(String scope, String key) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (!(app instanceof android.content.Context)) {
                return null;
            }
            android.content.ContentResolver cr =
                    ((android.content.Context) app).getContentResolver();
            return "global".equals(scope)
                    ? android.provider.Settings.Global.getString(cr, key)
                    : android.provider.Settings.System.getString(cr, key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static volatile String[] IN_DIR_CACHE;

    /**
     * 主题图标目录候选（只查 /data 下的"主题实际下发目录"，**绝不进 /system/etc/theme** ——
     * ����������������ָ������ͼ����������
     *   1) /data/bbkcore/download/style/&lt;N&gt;/icons   ← launcher 内置 aar 引擎查的就是这里
     *   2) /data/bbkcore/download/style/{1..4}/icons     （档位未知或 <N> 里没图时兜底）
     *   3) /data/bbkcore/theme/icons
     *   4) /data/bbkcore/theme/style/&lt;N&gt;/icons 与 {1..4}
     *   5) mThemePtah/icons（仅当 mThemePtah 落在 /data 下）
     */
    private static String[] themeIconDirs(Object inst) {
        String[] c = IN_DIR_CACHE;
        if (c != null) {
            return c;
        }
        String root = cfgStr("iconneedroot", "/data/bbkcore");
        while (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        int n = themeStyleIndex(inst);
        java.util.LinkedHashSet<String> d = new java.util.LinkedHashSet<>();
        if (n > 0) {
            d.add(root + "/download/style/" + n + "/icons/");
        }
        for (int i = 1; i <= 4; i++) {
            d.add(root + "/download/style/" + i + "/icons/");
        }
        d.add(root + "/theme/icons/");
        if (n > 0) {
            d.add(root + "/theme/style/" + n + "/icons/");
        }
        for (int i = 1; i <= 4; i++) {
            d.add(root + "/theme/style/" + i + "/icons/");
        }
        Object tp = fieldOf(inst, "mThemePtah");
        if (tp instanceof String && ((String) tp).startsWith("/data")) {
            String b = (String) tp;
            d.add(b.endsWith("/") ? b + "icons/" : b + "/icons/");
        }
        String[] a = d.toArray(new String[0]);
        IN_DIR_CACHE = a;
        log("ICONNEED dirs style=" + n + " -> " + java.util.Arrays.toString(a));
        return a;
    }

    /** ������"��ͼ"��������ֻ����������Ŀ¼���� icons/&lt;pkg&gt;.png������������·���� */
    private static String themeIconPathHit(Object inst, Class<?> vt, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        String[] dirs = themeIconDirs(inst);
        String[] names = iconNameCandidates(pkg);
        for (String dir : dirs) {
            for (String nm : names) {
                try {
                    File f = new File(dir + nm + ".png");
                    if (f.isFile() && f.length() > 0) {
                        return f.getAbsolutePath();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** pkg 也可能是 activity 名（framework 会用 act 再判一次），顺便按包名截断重试。 */
    private static String[] iconNameCandidates(String pkg) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        out.add(pkg);
        String s = pkg;
        for (int i = 0; i < 2; i++) {
            int dot = s.lastIndexOf('.');
            if (dot <= 0) {
                break;
            }
            s = s.substring(0, dot);
            if (s.isEmpty() || out.contains(s)) {
                break;
            }
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    private static String reuseThemePath(Class<?> vt, Object base) {
        if (!(base instanceof String)) {
            return null;
        }
        try {
            Object r = XposedHelpers.callStaticMethod(vt, "getReuseThemePath", (String) base);
            return r instanceof String ? (String) r : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 一次性 dump（只有 cfg iconneedlog=1 时打）：把判定要用到的每个字段/路径都摊开。 */
    private static void needDumpOnce(Object inst, Class<?> vt) {
        if (!IN_NEED_DUMPED.compareAndSet(true, false)) {
            return;
        }
        try {
            Object tp = fieldOf(inst, "mThemePtah");
            StringBuilder sb = new StringBuilder("ICONNEED dump themePath=").append(tp)
                    .append(" reuse=").append(reuseThemePath(vt, tp))
                    .append(" styleMode=").append(fieldOf(inst, "mStyleMode"))
                    .append(" useThemeIconByUser=").append(fieldOf(inst, "isUseThemeIconByUser"))
                    .append(" iconsNeedRedraw=").append(fieldOf(inst, "mIconsNeedRedraw"))
                    .append(" onlinePath=").append(fieldOf(inst, "isReadFromOnlinePath"));
            try {
                sb.append(" originByPath=").append(XposedHelpers.callStaticMethod(
                        vt, "isOriginByThemePath", new Class<?>[]{String.class}, tp));
            } catch (Throwable ignored) {
            }
            try {
                sb.append(" getThemePathNow=").append(
                        XposedHelpers.callStaticMethod(vt, "getThemePath"));
            } catch (Throwable ignored) {
            }
            log(sb.toString());
            String[] track = {"com.vivo.ai.copilot", "com.bbk.calendar", "com.android.filemanager",
                    "com.tencent.mobileqq", "com.vivo.space", "com.bbk.appstore",
                    "com.android.settings", "com.iqoo.secure", "com.android.bbkcalculator",
                    "com.bbk.theme", "com.android.bbkmusic", "com.android.bbk.lockscreen3",
                    "com.vivo.compass", "com.android.systemui"};
            for (String p : track) {
                log("ICONNEED png " + p + " -> " + themeIconPathHit(inst, vt, p));
            }
        } catch (Throwable t) {
            log("ICONNEED dump err " + t);
        }
    }

    /**
     * 诊断（cfg iconwhy=1）：查清"为什么某些应用图标没走 vivo 重绘"。
     * ����ͼ������ = framework �� com.vivo.content.IconRedrawManger.createIconBitmap()��
     *   isNeedRedraw(pkg, act) && !initFailed() -> redrawIcon()��mask + ������
     *   否则 drawableToBitmap(srcDrawable, true) 拉满 mIconSize 直接返回（直角、零留白、偏大）
     * 这里把这条判定链每环都打出来，并按 cfg iconsavepkg 里的包名另存结果位图。
     */
    private void hookIconWhy(final ClassLoader cl) {
        final Class<?> irm;
        try {
            irm = XposedHelpers.findClass("com.vivo.content.IconRedrawManger", cl);
        } catch (Throwable t) {
            log("ICONWHY no IconRedrawManger " + t);
            return;
        }
        // 0) 一次性 dump：字段 + 主题路径 + 主题内系统应用名单
        try {
            Object ctx = launcherCtx(cl);
            Object inst = ctx == null ? null : XposedHelpers.callStaticMethod(irm, "getInstance", ctx);
            if (inst != null) {
                StringBuilder sb = new StringBuilder("ICONWHY irm dump:");
                sb.append(" needRedraw=").append(fieldOf(inst, "mIconsNeedRedraw"))
                        .append(" styleMode=").append(fieldOf(inst, "mStyleMode"))
                        .append(" themePath=").append(fieldOf(inst, "mThemePtah"))
                        .append(" useThemeIconByUser=").append(fieldOf(inst, "isUseThemeIconByUser"))
                        .append(" vivoStyleTheme=").append(fieldOf(inst, "mVivoStyleTheme"))
                        .append(" openTheme=").append(fieldOf(inst, "mOpenTheme"))
                        .append(" iconSize=").append(fieldOf(inst, "mIconSize"))
                        .append(" varRadius=").append(fieldOf(inst, "mVariableIconRadius"))
                        .append(" roundRadius=").append(fieldOf(inst, "mRoundIconRadius"))
                        .append(" initFailed=").append(XposedHelpers.callMethod(inst, "initFailed"));
                log(sb.toString());
                try {
                    Class<?> vt = XposedHelpers.findClass("com.vivo.content.VivoTheme", cl);
                    Object list = XposedHelpers.getStaticObjectField(vt, "mSystemAppInThemeList");
                    Object tp = fieldOf(inst, "mThemePtah");
                    log("ICONWHY VivoTheme originByThemePath="
                            + XposedHelpers.callStaticMethod(vt, "isOriginByThemePath",
                            new Class<?>[]{String.class}, tp)
                            + " systemAppInThemeList(" + (list instanceof java.util.List
                            ? ((java.util.List<?>) list).size() : -1) + ")=" + list);
                } catch (Throwable t) {
                    log("ICONWHY VivoTheme dump err " + t);
                }
            }
        } catch (Throwable t) {
            log("ICONWHY dump err " + t);
        }
        // 1) isNeedRedraw(pkg, act)
        try {
            XposedBridge.hookAllMethods(irm, "isNeedRedraw", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        log("ICONWHY needRedraw pkg=" + p.args[0] + " act=" + p.args[1]
                                + " -> " + p.getResult());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("ICONWHY hook isNeedRedraw FAILED " + t);
        }
        // 2) isThemePackageIcon(pkg)
        try {
            XposedBridge.hookAllMethods(irm, "isThemePackageIcon", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        log("ICONWHY themePkg " + p.args[0] + " -> " + p.getResult());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("ICONWHY hook isThemePackageIcon FAILED " + t);
        }
        // 3) initFailed()
        try {
            XposedBridge.hookAllMethods(irm, "initFailed", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (WHY_INIT.incrementAndGet() > 3) {
                        return;
                    }
                    try {
                        log("ICONWHY initFailed -> " + p.getResult());
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("ICONWHY hook initFailed FAILED " + t);
        }
        // 4) createIconBitmap（两条重载）：入参 drawable 类型 + 产物尺寸/内容，按包名存图
        try {
            XposedBridge.hookAllMethods(irm, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (cfgInt("iconlog", 1) == 0) {
                        return;
                    }
                    try {
                        Object d = null;
                        for (Object a : p.args) {
                            if (a instanceof Drawable) {
                                d = a;
                                break;
                            }
                        }
                        log("ICONWHY cib IN " + argsText(p) + " d=" + drawableInfo(d));
                        if (d instanceof Drawable && cfgInt("iconsave", 0) == 1) {
                            String pkg0 = String.valueOf(p.args.length > 2 ? p.args[2] : "?");
                            if (isPkgIn(cfgStr("iconsavepkg", ""), pkg0)) {
                                saveDrawable((Drawable) d, "in_" + pkg0);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        log("ICONWHY cib OUT " + argsText(p) + " -> " + resultText(p));
                        Object r = p.getResult();
                        if (r instanceof Bitmap && cfgInt("iconsave", 0) == 1) {
                            String pkg = String.valueOf(p.args.length > 2 ? p.args[2] : "?");
                            if (isPkgIn(cfgStr("iconsavepkg", ""), pkg)) {
                                saveBitmap((Bitmap) r, "why_" + pkg);
                            }
                        }
                    } catch (Throwable t) {
                        log("ICONWHY cib err " + t);
                    }
                }
            });
            log("hooked IconRedrawManger(why)");
        } catch (Throwable t) {
            log("ICONWHY hook createIconBitmap FAILED " + t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger WHY_INIT =
            new java.util.concurrent.atomic.AtomicInteger(0);

    /**
     * 诊断（cfg aareye=1，只在 launcher 进程）：桌面图标在 launcher 里根本不走 framework 的
     * com.vivo.content.IconRedrawManger，而是走内置 aar 引擎 com.example.iconredrawmanager.IconRedrawManager；
     * 而且 IconManager 为 Dock（hotseat）单独持有另一个实例。这里把
     *   - 引擎构造参数（第 3 参 = radius，第 4 参 = styleMode，第 5 参 = isBigIcon）
     *   - 每次 createIconBitmap 的实参、实例字段（radius 家族 / needRedraw / 主题路径 / mask 尺寸）
     *   - 调用来源（DOCK / GRID / OTHER）
     * 全部打出来，用来钉死"同一屏两种半径"的成因。
     */
    private static final ThreadLocal<String> AAR_MARK = new ThreadLocal<String>();
    private static final java.util.concurrent.atomic.AtomicInteger AAR_EYE =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private void hookAarEye(final ClassLoader cl) {
        final Class<?> aar;
        try {
            aar = XposedHelpers.findClass("com.example.iconredrawmanager.IconRedrawManager", cl);
        } catch (Throwable t) {
            log("AAREYE no IconRedrawManager(aar) " + t);
            return;
        }
        try {
            Class<?> im = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", cl);
            try {
                XposedBridge.hookAllMethods(im, "getExploreHotseatIcon", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        AAR_MARK.set("DOCK");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        AAR_MARK.remove();
                    }
                });
                log("AAREYE hooked DOCK: IconManager.getExploreHotseatIcon");
            } catch (Throwable t) {
                log("AAREYE dock hook FAILED " + t);
            }
            try {
                XposedBridge.hookAllMethods(im, "getExploreWorkspaceIcon", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        AAR_MARK.set("GRID");
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        AAR_MARK.remove();
                    }
                });
                log("AAREYE hooked GRID: IconManager.getExploreWorkspaceIcon");
            } catch (Throwable t) {
                log("AAREYE grid hook FAILED " + t);
            }
        } catch (Throwable t) {
            log("AAREYE no IconManager " + t);
        }
        // cfg aareye: 0=off, 1=修复（统一 Dock/网格的引擎构造半径与 per-call 半径）+ 精简日志,
        //             2=修复 + 全字段日志（排查用）。
        final int aarMode = cfgInt("aareye", 0);
        final boolean aarFix = aarMode >= 1;
        try {
            XposedBridge.hookAllConstructors(aar, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!aarFix) {
                        return;
                    }
                    try {
                        // <init>(Context, themePath, int radius, int styleMode, boolean isBigIcon)
                        if (p.args.length >= 5) {
                            if (p.args[2] instanceof Integer && ((Integer) p.args[2]) == -10) {
                                p.args[2] = 10;
                            }
                            if (Boolean.TRUE.equals(p.args[4])) {
                                p.args[4] = Boolean.FALSE;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        log("AAREYE ctor obj=" + Integer.toHexString(System.identityHashCode(p.thisObject))
                                + " args=" + argsText(p)
                                + " -> radius=" + fieldOf(p.thisObject, "mVariableIconRadius")
                                + " styleMode=" + fieldOf(p.thisObject, "mStyleMode")
                                + " bigIcon=" + fieldOf(p.thisObject, "mIsBigIcon")
                                + " originTheme=" + fieldOf(p.thisObject, "mOriginThemePath"));
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            log("AAREYE ctor hook FAILED " + t);
        }
        try {
            XposedBridge.hookAllMethods(aar, "createIconBitmap", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (aarFix) {
                        aarFixArgs(p);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    aarLog(p, aarMode >= 2 ? "cib" : "FIXcib");
                }
            });
            log("hooked aar IconRedrawManager.createIconBitmap(aareye)");
        } catch (Throwable t) {
            log("AAREYE hook createIconBitmap FAILED " + t);
        }
        // 开放档（style 4）真正走的出口：createOpenIconBitmap(drawable, ctx)
        // 以及简化风格 createSimpleStyleIcon / 动态时钟 createClockIconBitmap。
        String[] more = {"createOpenIconBitmap", "createSimpleStyleIcon", "createClockIconBitmap",
                "getCurrentRadiusBitmap", "redrawIcon"};
        for (final String mn : more) {
            try {
                XposedBridge.hookAllMethods(aar, mn, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        if (aarFix && ("redrawIcon".equals(mn) || "createSimpleStyleIcon".equals(mn))) {
                            aarFixArgs(p);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        if (aarMode >= 2) {
                            aarLog(p, mn);
                        }
                    }
                });
                log("hooked aar " + mn + "(aareye)");
            } catch (Throwable t) {
                log("AAREYE hook " + mn + " FAILED " + t);
            }
        }
    }

    /** 把引擎里的"哨兵半径" -10 统一改成 10（与网格实例一致）。 */
    private static void aarFixArgs(XC_MethodHook.MethodHookParam p) {
        try {
            for (int i = 0; i < p.args.length; i++) {
                if (p.args[i] instanceof Integer && ((Integer) p.args[i]) == -10) {
                    p.args[i] = 10;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 诊断（cfg aareye>=2）：引擎入口一次都没被调用，说明屏幕图标来自别处。
     * 这里把 launcher 侧所有可疑的"图标产物"方法都挂上，只打印 名称 + 实参 + 产物尺寸 + 调用栈，
     * 用来定位真正的出口（类名都是 launcher apk 里混淆后的真实名字）。
     */
    private static final java.util.concurrent.atomic.AtomicInteger CHAIN_N =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private void hookAarChain(final ClassLoader cl) {
        String[][] spec = {
                {"com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", "getExploreWorkspaceIcon"},
                {"com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", "getExploreHotseatIcon"},
                {"com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", "getExploreAppIcon"},
                {"com.bbk.launcher2.launcherIcon.data.iconcache.IconManager", "getBitmap"},
                {"com.bbk.launcher2.launcherIcon.ui.icon.ComponentIcon", "f8"},
                {"w8.i", "H"}, {"w8.i", "y"}, {"w8.i", "z"},
                {"a8.b", "U"}, {"a8.f", "L"}, {"a8.a", "g"}, {"a8.d", "i"}, {"a8.d", "r"},
                {"z9.f", "a"}, {"ye.a", "a"},
        };
        for (final String[] sp : spec) {
            try {
                Class<?> c = XposedHelpers.findClass(sp[0], cl);
                XposedBridge.hookAllMethods(c, sp[1], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            if (CHAIN_N.incrementAndGet() > 120) {
                                return;
                            }
                            Object r = p.getResult();
                            String rs;
                            if (r instanceof Bitmap) {
                                Bitmap bm = (Bitmap) r;
                                rs = bm.getWidth() + "x" + bm.getHeight() + " bleed=" + bleedScore(bm);
                            } else {
                                rs = String.valueOf(r);
                            }
                            StringBuilder sb = new StringBuilder("CHAIN ")
                                    .append(sp[0].substring(sp[0].lastIndexOf('.') + 1))
                                    .append('.').append(sp[1])
                                    .append(' ').append(AAR_MARK.get() == null ? "-" : AAR_MARK.get())
                                    .append(" nargs=").append(p.args.length);
                            for (int i = 0; i < p.args.length; i++) {
                                if (p.args[i] instanceof Integer) {
                                    sb.append(" a").append(i).append('=').append(p.args[i]);
                                }
                            }
                            sb.append(" -> ").append(rs).append(" at=").append(stackBrief(3));
                            log(sb.toString());
                        } catch (Throwable ignored) {
                        }
                    }
                });
                log("CHAIN hooked " + sp[0] + "." + sp[1]);
            } catch (Throwable t) {
                log("CHAIN skip " + sp[0] + "." + sp[1] + " : " + t);
            }
        }
    }

    /** 统一打印一次 aar 引擎调用现场（实例字段 + 实参 + 产物 + 调用栈）。 */
    private void aarLog(XC_MethodHook.MethodHookParam p, String tag) {
        try {
            if (AAR_EYE.incrementAndGet() > 240) {
                return;
            }
            String pkg = null;
            String act = null;
            if (p.args.length > 2) {
                if (p.args[1] instanceof Drawable && p.args[2] instanceof String) {
                    pkg = (String) p.args[2];
                    if (p.args.length > 3 && p.args[3] instanceof String) {
                        act = (String) p.args[3];
                    }
                } else if (p.args[1] instanceof String) {
                    pkg = (String) p.args[1];
                    if (p.args[2] instanceof String) {
                        act = (String) p.args[2];
                    }
                }
            }
            Object r = p.getResult();
            StringBuilder sb = new StringBuilder("AAREYE ")
                    .append(tag)
                    .append(' ').append(AAR_MARK.get() == null ? "OTHER" : AAR_MARK.get())
                    .append(" obj=").append(Integer.toHexString(
                            System.identityHashCode(p.thisObject)))
                    .append(" nargs=").append(p.args.length)
                    .append(" pkg=").append(pkg)
                    .append(" act=").append(act);
            for (int i = 0; i < p.args.length; i++) {
                if (p.args[i] instanceof Integer) {
                    sb.append(" a").append(i).append('=').append(p.args[i]);
                }
            }
            sb.append(" varR=").append(fieldOf(p.thisObject, "mVariableIconRadius"))
                    .append(" defR=").append(fieldOf(p.thisObject, "mDefaultVariableIconRadius"))
                    .append(" roundR=").append(fieldOf(p.thisObject, "mRoundIconRadius"))
                    .append(" maxR=").append(fieldOf(p.thisObject, "mVariableIconMaxRadius"))
                    .append(" need=").append(fieldOf(p.thisObject, "mIconsNeedRedraw"))
                    .append(" std=").append(fieldOf(p.thisObject, "mStandardShape"))
                    .append(" supR=").append(fieldOf(p.thisObject, "mSupportIconRaduisChange"))
                    .append(" bigIcon=").append(fieldOf(p.thisObject, "mIsBigIcon"))
                    .append(" mask=").append(fieldOf(p.thisObject, "mIconMaskWidth"))
                    .append(" cont=").append(fieldOf(p.thisObject, "mIconContentWidth"))
                    .append(" theme=").append(fieldOf(p.thisObject, "mThemePtah"));
            try {
                sb.append(" open=").append(XposedHelpers.callMethod(p.thisObject, "isOpenThemeStyle"));
            } catch (Throwable ignored) {
            }
            try {
                sb.append(" initFailed=")
                        .append(XposedHelpers.callMethod(p.thisObject, "initFailed"));
            } catch (Throwable ignored) {
            }
            try {
                sb.append(" nr=")
                        .append(XposedHelpers.callMethod(p.thisObject, "isNeedRedraw", pkg, act));
            } catch (Throwable ignored) {
            }
            if (r instanceof Bitmap) {
                Bitmap bm = (Bitmap) r;
                sb.append(" out=").append(bm.getWidth()).append('x').append(bm.getHeight())
                        .append(" bleed=").append(bleedScore(bm));
            } else {
                sb.append(" out=").append(r);
            }
            sb.append(" at=").append(stackBrief(4));
            log(sb.toString());
        } catch (Throwable t) {
            log("AAREYE err " + t);
        }
    }

    /** 只保留 "类名.方法名(文件:行)" 的最内几帧，避免日志爆炸。 */
    private static String stackBrief(int n) {
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            StringBuilder sb = new StringBuilder();
            int used = 0;
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn == null || cn.contains("LauncherAnimProbe")
                        || cn.startsWith("de.robv") || cn.startsWith("java.lang")
                        || cn.startsWith("com.example.iconredrawmanager")) {
                    continue;
                }
                if (used++ >= n) {
                    break;
                }
                sb.append(used == 1 ? "" : "<")
                        .append(cn.substring(cn.lastIndexOf('.') + 1))
                        .append('.').append(e.getMethodName()).append(':').append(e.getLineNumber());
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** ��������������д�������� */
    private static Object fieldOf(Object obj, String name) {
        try {
            return XposedHelpers.getObjectField(obj, name);
        } catch (Throwable t) {
            return "?" + name;
        }
    }

    private static Object launcherCtx(ClassLoader cl) {
        try {
            Class<?> ba = XposedHelpers.findClass(
                    "com.bbk.launcher2.launcherCommon.BaseApplication", cl);
            return XposedHelpers.callStaticMethod(ba, "d");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * system_app（settings / systemui 等 uid 1000）读不到 /data/local/tmp/lafix.cfg（SELinux shell_data_file），
     * 若自己 data 目录下有副本就改读副本，让 iconneed / iconforce2 这类逐进程开关在这些进程里真的生效。
     */
    private static void useOwnCfgIfAny(android.content.pm.ApplicationInfo ai) {
        try {
            if (ai == null || ai.dataDir == null) {
                return;
            }
            File own = new File(ai.dataDir, "files/lafix.cfg");
            if (own.isFile()) {
                String p = own.getAbsolutePath();
                if (!p.equals(cfgPath)) {
                    cfgPath = p;
                    if ("1".equals(cfg().get("iconneedlog"))) {
                        log("CFG switch cfgPath=" + p);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static String cfgStr(String k, String def) {
        try {
            String s = cfg().get(k);
            if (s == null || s.isEmpty()) {
                return def;
            }
            return s.trim();
        } catch (Throwable t) {
            return def;
        }
    }

    private static String argsText(XC_MethodHook.MethodHookParam p) {
        StringBuilder sb = new StringBuilder();
        if (p.args != null) {
            for (Object a : p.args) {
                if (a instanceof String) {
                    String s = (String) a;
                    if (!s.isEmpty()) {
                        sb.append(s).append(' ');
                    }
                }
            }
        }
        return sb.toString().trim();
    }

    private static String resultText(XC_MethodHook.MethodHookParam p) {
        Object r = p.getResult();
        if (r instanceof Bitmap) {
            return ((Bitmap) r).getWidth() + "x" + ((Bitmap) r).getHeight();
        }
        return String.valueOf(r);
    }

    private void hookDeviceType(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod("android.util.FtDeviceInfo", cl, "getDeviceType",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            String v = cfg().get("devicetype");
                            if (v != null && !v.trim().isEmpty()) {
                                p.setResult(v.trim());
                            }
                        }
                    });
            log("hooked FtDeviceInfo.getDeviceType");
        } catch (Throwable t) {
            log("hook getDeviceType FAILED " + t);
        }
    }

    private void hookAccountFix(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.bbk.account.base.utils.AccountUtils", cl, "shouldCancelSpilt",
                    Activity.class,
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam p) {
                            log("shouldCancelSpilt -> forced false");
                            return Boolean.FALSE;
                        }
                    });
            log("hooked shouldCancelSpilt");
        } catch (Throwable t) {
            log("hook shouldCancelSpilt FAILED: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    "com.bbk.account.base.utils.AccountUtils", cl,
                    "startActivityAndCancelBreakIfNeed",
                    Activity.class, Intent.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            if (p.args != null && p.args.length > 1 && p.args[1] instanceof Intent) {
                                Intent it = (Intent) p.args[1];
                                int before = it.getFlags();
                                int cleared = before & ~(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                                if (cleared != before) {
                                    it.setFlags(cleared);
                                }
                                log("startActivity flags " + Integer.toHexString(before)
                                        + " -> " + Integer.toHexString(cleared));
                            }
                        }
                    });
            log("hooked startActivityAndCancelBreakIfNeed");
        } catch (Throwable t) {
            log("hook startActivity FAILED: " + t);
        }
    }

    /**
     * 设置首页「指纹、面部与密码」磁贴（priority = TYPE_FINGER = -4050）。
     *
     * vivo 的 TileUtils.isItemEnabled() 对 -4050 走 isUnionFingerOrFaceTileEnable()：
     *   face 支持时：只放开 FingerpintAndFaceSettingsActivity 这个 tile（返回 true 的条件里
     *                class 名必须等于它）；
     *   finger 支持时：反过来把 FingerpintAndFaceSettingsActivity 关掉（改走指纹页）。
     * 目标设备的 vendor 既没有 android.hardware.fingerprint，也没有
     * android.hardware.biometrics.face / vendor.vivo.hardware.biometrics.face
     * ⇒ BiometricsUtils 两个都 false ⇒ 磁贴整块消失，设置里就找不到「更改锁屏密码」。
     *
     * 这里只放开这一个 tile 的启用判定：页面内部仍按真实硬件能力渲染（无生物识别时只显示
     * ������ �� ����/��������������+ �������� + ��˽��Ӧ��������������α��ָ��/����������
     * cfg: pwdtile=1 开（默认），0 关。
     */
    private void hookPwdTile(ClassLoader cl) {
        if ("0".equals(cfg().get("pwdtile"))) {
            log("pwdtile=0, skip");
            return;
        }
        try {
            Class<?> tileCls = XposedHelpers.findClass(
                    "com.vivo.settings.settingslib.drawer.Tile", cl);
            XposedHelpers.findAndHookMethod(
                    "com.vivo.settings.settingslib.drawer.TileUtils", cl,
                    "isUnionFingerOrFaceTileEnable",
                    Context.class, tileCls,
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam p) {
                            Object tile = (p.args != null && p.args.length > 1) ? p.args[1] : null;
                            String cls = "?";
                            try {
                                Object cn = XposedHelpers.callMethod(tile, "getIntent");
                                if (cn instanceof Intent && ((Intent) cn).getComponent() != null) {
                                    cls = ((Intent) cn).getComponent().getClassName();
                                }
                            } catch (Throwable ignored) {
                            }
                            // 只放开「面部与密码」这一个 tile；别的 -4050 tile（如 VivoTempSecurity）
                            // ����������Ϊ����������������һ����������
                            boolean allow = "com.android.settings.Settings$FingerpintAndFaceSettingsActivity"
                                    .equals(cls);
                            Object cat = "?";
                            Object pr = "?";
                            try {
                                cat = XposedHelpers.getObjectField(tile, "category");
                                pr = XposedHelpers.getObjectField(tile, "priority");
                            } catch (Throwable ignored) {
                            }
                            log("pwdtile: tile=" + cls + " cat=" + cat + " prio=" + pr + " -> " + allow);
                            return allow ? Boolean.TRUE : Boolean.FALSE;
                        }
                    });
            log("hooked TileUtils.isUnionFingerOrFaceTileEnable (pwdtile)");
        } catch (Throwable t) {
            log("hook TileUtils FAILED: " + t);
        }
    }

    /**
     * 诊断：把首页 getCategories() 的结果整体打印出来（分类 key + 每个 tile 的类名/优先级）。
     * cfg: pwddiag=1 打开，默认关。
     */
    private void hookTileDiag(ClassLoader cl) {
        if (!"1".equals(cfg().get("pwddiag"))) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    "com.vivo.settings.settingslib.drawer.TileUtils", cl,
                    "getCategories", Context.class, java.util.Map.class, boolean.class,
                    String.class, String.class, boolean.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object res = p.getResult();
                                if (!(res instanceof java.util.List)) {
                                    log("tilediag: result=" + res);
                                    return;
                                }
                                java.util.List cats = (java.util.List) res;
                                log("tilediag: categories=" + cats.size());
                                for (Object c : cats) {
                                    String key = String.valueOf(XposedHelpers.getObjectField(c, "key"));
                                    String title = String.valueOf(XposedHelpers.getObjectField(c, "title"));
                                    log("tilediag: cat " + key + " title=" + title);
                                    Object tiles = XposedHelpers.getObjectField(c, "tiles");
                                    if (tiles instanceof java.util.List) {
                                        for (Object t : (java.util.List) tiles) {
                                            Object it = XposedHelpers.getObjectField(t, "intent");
                                            Object pr = XposedHelpers.getObjectField(t, "priority");
                                            log("tilediag:    tile " + pr + " " + it);
                                        }
                                    }
                                }
                            } catch (Throwable t) {
                                log("tilediag FAILED: " + t);
                            }
                        }
                    });
            log("hooked TileUtils.getCategories (pwddiag)");
        } catch (Throwable t) {
            log("hook TileUtils.getCategories FAILED: " + t);
        }
    }

    /**
     * ����ҳ������������������ָ������������������������������������
     *
     * 标题来自磁贴 meta-data com.android.settings.title；vivo 只在
     * SettingsHomeTileUtils.updateTileTitle() 里、且 face 支持而指纹不支持时才换成
     * R.string.face_name（面部）。本机两个都不支持，所以一直用原始的
     * 「指纹、面部与密码」。这里在 after 阶段直接把标题改写掉。
     * cfg: pwdtiletitle=1 开（默认），0 关。
     */
    private void hookTileTitle(ClassLoader cl) {
        if ("0".equals(cfg().get("pwdtiletitle"))) {
            log("pwdtiletitle=0, skip");
            return;
        }
        try {
            Class<?> tileCls = XposedHelpers.findClass(
                    "com.vivo.settings.settingslib.drawer.Tile", cl);
            XposedHelpers.findAndHookMethod(
                    "com.android.settings.SettingsHomeTileUtils", cl,
                    "updateTileTitle", Context.class, tileCls,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object tile = (p.args != null && p.args.length > 1) ? p.args[1] : null;
                                if (tile == null) {
                                    return;
                                }
                                Object pr = XposedHelpers.getObjectField(tile, "priority");
                                if (!(pr instanceof Integer) || ((Integer) pr) != -4050) {
                                    return;
                                }
                                Object it = XposedHelpers.getObjectField(tile, "intent");
                                String cls = (it instanceof Intent && ((Intent) it).getComponent() != null)
                                        ? ((Intent) it).getComponent().getClassName() : "";
                                if (!"com.android.settings.Settings$FingerpintAndFaceSettingsActivity".equals(cls)) {
                                    return;
                                }
                                XposedHelpers.setObjectField(tile, "title", "面部与密码");
                                XposedHelpers.setIntField(tile, "titleRes", 0);
                                if (!"0".equals(cfg().get("pwdtileicon"))) {
                                    Context ctx = (Context) p.args[0];
                                    int id = ctx.getResources().getIdentifier(
                                            "ic_settings_face", "drawable", "com.android.settings");
                                    if (id > 0) {
                                        Object icon = XposedHelpers.callStaticMethod(
                                                XposedHelpers.findClass("android.graphics.drawable.Icon", cl),
                                                "createWithResource", "com.android.settings", id);
                                        XposedHelpers.setObjectField(tile, "icon", icon);
                                    }
                                }
                                log("pwdtiletitle: tile title -> 面部与密码 (icon "
                                        + cfg().get("pwdtileicon") + ")");
                            } catch (Throwable t) {
                                log("pwdtiletitle FAILED: " + t);
                            }
                        }
                    });
            log("hooked SettingsHomeTileUtils.updateTileTitle (pwdtiletitle)");
        } catch (Throwable t) {
            log("hook updateTileTitle FAILED: " + t);
        }
    }

    /**
     * �������� �� ��ȫ �� ������ȫ����������һ������������������������������
     *
     * ����û��ָ��/����Ӳ����vivo ����ָ������������������������������
     * 而带 *_for_no_biometric 的那套无生物识别页面（VivoSecurityAndPrivacySettings）
     * 在这版平板配置里根本没有挂到任何 Activity 上 ⇒ 设置里没有任何改锁屏密码的入口。
     * ����ֱ��������������������ȫ������ҳ����������ȥ����������
     * Settings$FingerpintAndFaceSettingsActivity（面部与密码）页。
     * cfg: pwdentry=1 开（默认），0 关。
     */
    private void hookLockPwdEntry(ClassLoader cl) {
        if ("0".equals(cfg().get("pwdentry"))) {
            log("pwdentry=0, skip");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(
                    "com.android.settings.security.SecurityAdvancedSettings", cl,
                    "onCreate", android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object frag = p.thisObject;
                                Object screen = XposedHelpers.callMethod(frag, "getPreferenceScreen");
                                if (screen == null) {
                                    log("pwdentry: no preference screen");
                                    return;
                                }
                                if (XposedHelpers.callMethod(frag, "findPreference",
                                        "vivo_lock_password_entry") != null) {
                                    return;
                                }
                                Context ctx = null;
                                try {
                                    ctx = (Context) XposedHelpers.callMethod(frag, "getPrefContext");
                                } catch (Throwable ignored) {
                                }
                                if (ctx == null) {
                                    try {
                                        ctx = (Context) XposedHelpers.callMethod(frag, "getContext");
                                    } catch (Throwable ignored) {
                                    }
                                }
                                if (ctx == null) {
                                    log("pwdentry: no context");
                                    return;
                                }
                                Class<?> prefCls = XposedHelpers.findClass(
                                        "androidx.preference.Preference", cl);
                                Object pref = XposedHelpers.newInstance(prefCls, ctx);
                                XposedHelpers.callMethod(pref, "setKey", "vivo_lock_password_entry");
                                XposedHelpers.callMethod(pref, "setTitle", "面部与密码（锁屏密码）");
                                XposedHelpers.callMethod(pref, "setSummary", "更改或关闭锁屏密码");
                                Intent it = new Intent();
                                it.setClassName("com.android.settings",
                                        "com.android.settings.Settings$FingerpintAndFaceSettingsActivity");
                                XposedHelpers.callMethod(pref, "setIntent", it);
                                XposedHelpers.callMethod(pref, "setOrder", -1000);
                                XposedHelpers.callMethod(screen, "addPreference", pref);
                                log("pwdentry: injected into SecurityAdvancedSettings");
                            } catch (Throwable t) {
                                log("pwdentry inject FAILED: " + t);
                            }
                        }
                    });
            log("hooked SecurityAdvancedSettings.onCreatePreferences (pwdentry)");
        } catch (Throwable t) {
            log("hook SecurityAdvancedSettings FAILED: " + t);
        }
    }
}
