package com.tb710.fixall;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-21 v2 (logs 203): commshare reconnect.
 *
 * v1 mistake: only called com.vivo.connbase.nfc.a.r(false) (BR pre-connect manager) while BR was
 * already connected, so it idled forever.
 *
 * v2 real path (progt/m2/jadx_findings.md + one real request captured on 2026-11-21 18:4x):
 *
 *   "start commshare" button -> business option `key_start_communication` + serviceId `vdfs_comm_share`
 *   -> inside connbase: ApiManager.getInstance().getConnCoworkApi() (== ApiManager$ConnCoworkStub)
 *   -> serviceDispatch(dispatchJson, IServiceCallback)
 *   -> BizRequestManager.H(deviceId, serviceId, json, cb) -> (binder) -> com.vivo.vmdri
 *      z.f$c.dispatchService -> startCommShareByUser
 *   -> back into VivoConnectService$Client.connect(Messenger, devName, dd, json, cb) with
 *      json = {"transfer_mode":1,"service_id":"com.vivo.vdfs.device.connect.BR","need_wake_up":true,
 *              "data_amount":0,"accept_timeout":10000,"extra_info":"{\"brOnly\":true,...}",
 *              "connect_channel":0,"sdk_go_creator":0,"is_need_bond":false}
 *
 * So v2 does two things:
 *   1) CAPTURE: hook ConnCoworkStub.serviceDispatch / setSwitch, remember the real dispatchJson
 *      (it carries deviceId) and persist it into connbase's own files dir (survives restarts);
 *   2) REPLAY: when "lost" (BR connected but gsm.sim.state has no LOADED) and the retry step fires,
 *      replay that cached dispatchJson through serviceDispatch with a dynamic-proxy callback.
 *      When nothing is cached yet, fall back to the v1 BR pre-connect.
 *
 * Last resort (heavily rate limited): after 6 failed replays and >30 min since the previous one,
 * restart connbase itself - the equivalent of the manual `kill -9 com.vivo.connbase` trick that
 * logs/200 section 4.5 proved recovers in 13-16 s. It restarts this process (hooks reinstall).
 */
public class CommReconnect implements IXposedHookLoadPackage {

    private static final String TAG = "CommReconnect";
    private static final String CLS_ACM = "com.vivo.connbase.nfc.a";
    private static final String CLS_SM = "com.vivo.connbase.classicBluetooth.c";
    private static final String CLS_API = "com.vivo.connbase.connectcenter.ApiManager";
    private static final String CLS_STUB = "com.vivo.connbase.connectcenter.ApiManager$ConnCoworkStub";
    private static final String CLS_IFACE = "com.vivo.connbase.connectcenter.IServiceCallback";
    private static final String SERVICE_ID = "vdfs_comm_share";
    /** Pkgs we install into: connect events happen in com.vivo.connbase, ApiManager/ConnCoworkStub
     *  lives in the separate UI package com.vivo.connbase.connectcenter (uid 10052). */
    private static final String PKG_CONNBASE = "com.vivo.connbase";
    private static final String PKG_CENTER = "com.vivo.connbase.connectcenter";
    /** Root-seeded copy of a real dispatch json (0644, readable by app uids). */
    private static final String SEED_FILE = "/data/local/tmp/comm_dispatch_seed.json";



    private static final long[] DELAYS = {1500, 6000, 10000, 15000, 20000, 30000, 40000, 60000, 120000};
    private static final long TICK_MS = 10000;
    private static final int SELF_KILL_AFTER = 6;
    private static final long SELF_KILL_COOLDOWN = 1800000L;

    private ClassLoader loader;
    private Handler handler;
    private int step;
    private int diag;
    private long nextAttemptAt;
    private boolean lastConnected = true;
    private int attempts;
    private int replayFailStreak;
    private long lastSelfKillAt;
    /** Latched once the sharing was seen working, so FALLBACK never fires before that. */
    private boolean everConnected;

    /** Last real dispatch JSON (shared between the hook and the ticker: same process). */
    private static volatile String cachedDispatch;
    private static volatile String cachedDeviceId;
    private static volatile Object cachedCallback;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG_CONNBASE.equals(lp.packageName) && !PKG_CENTER.equals(lp.packageName)) return;
        loader = lp.classLoader;
        final String tag = lp.packageName + "/" + lp.processName;
        try {
            installDispatchProbe(tag);
        } catch (Throwable t) {
            log("[" + tag + "] dispatch probe install failed: " + t);
        }
        try {
            cachedDispatch = loadPersisted();
            if (cachedDispatch != null) log("cached dispatch loaded (" + cachedDispatch.length() + " chars)");
        } catch (Throwable t) {
            log("load cached failed: " + t);
        }
        try {
            // Only the connbase process owns BR/BT/ApiManager state; running the ticker elsewhere
            // just produced duplicate replays and a self-kill loop against the UI process (v3 test).
            if (!PKG_CONNBASE.equals(lp.processName)) {
                log("[" + tag + "] probe only (ticker lives in " + PKG_CONNBASE + ")");
                return;
            }
            handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(tick, TICK_MS);
            log("v5 watchdog installed (delays=" + DELAYS.length + ")");
        } catch (Throwable t) {
            log("install failed: " + t);
        }
    }

    // ---------------------------------------------------------------- probe / cache

    private void installDispatchProbe(final String tag) {
        Class<?> stub;
        try {
            stub = XposedHelpers.findClass(CLS_STUB, loader);
        } catch (Throwable t) {
            log("[" + tag + "] ConnCoworkStub not in this package (" + t + ")");
            return;
        }
        XposedBridge.hookAllMethods(stub, "serviceDispatch", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(XC_MethodHook.MethodHookParam p) {
                try {
                    if (p.args == null || p.args.length == 0) return;
                    Object a0 = p.args[0];
                    if (!(a0 instanceof String)) return;
                    String json = (String) a0;
                    log("[" + tag + "] serviceDispatch json=" + json);
                    if (json.contains(SERVICE_ID) || json.contains("key_start_communication")) {
                        cachedDispatch = json;
                        // The real callback is an AIDL Binder forwarded cross-process to vmdri
                        // (c5.c.java:1162); keep it so a replay can still receive onResult.
                        if (p.args.length > 1 && p.args[1] != null) cachedCallback = p.args[1];
                        persist(json);
                    }
                } catch (Throwable t) {
                    log("probe catch: " + t);
                }
            }
        });
        log("[" + tag + "] hooked ConnCoworkStub.serviceDispatch");

        try {
            XposedBridge.hookAllMethods(stub, "setSwitch", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(XC_MethodHook.MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length < 2) return;
                        String dev = String.valueOf(p.args[0]);
                        String svc = String.valueOf(p.args[1]);
                        if (svc != null && svc.contains(SERVICE_ID)) {
                            cachedDeviceId = dev;
                            log("[" + tag + "] setSwitch serviceId=" + svc + " deviceId=" + dev + " enable=" + p.args[2]);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("[" + tag + "] hooked ConnCoworkStub.setSwitch");
        } catch (Throwable t) {
            log("setSwitch hook failed: " + t);
        }
    }

    /** Resolved lazily every time: at IXposedHookLoadPackage time the app context is still null. */
    private File appCacheFile() {
        try {
            Context ctx = currentContext();
            if (ctx != null) {
                File d = ctx.getFilesDir();
                if (d != null) return new File(d, "comm_dispatch.json");
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Context currentContext() {
        try {
            Object app = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("de.robv.android.xposed.AndroidAppHelper", loader),
                    "currentApplication");
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private void persist(String json) {
        try {
            File f = appCacheFile();
            if (f == null) {
                log("persist skipped: no app context yet");
                return;
            }
            FileOutputStream os = new FileOutputStream(f, false);
            os.write(json.getBytes("UTF-8"));
            os.close();
            log("cached dispatch -> " + f);
        } catch (Throwable t) {
            log("persist failed: " + t);
        }
    }

    private String loadPersisted() {
        String s = readFile(appCacheFile());
        if (s != null) return s;
        // root-seeded fallback (0644 under /data/local/tmp is readable by app uids)
        return readFile(new File(SEED_FILE));
    }

    private String readFile(File f) {
        try {
            if (f == null || !f.exists() || f.length() <= 0 || f.length() > 8192) return null;
            FileInputStream is = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            int n = is.read(buf);
            is.close();
            return n > 0 ? new String(buf, 0, n, "UTF-8") : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- tick

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                evaluate();
            } catch (Throwable t) {
                log("tick error: " + t);
            } finally {
                try {
                    handler.postDelayed(this, TICK_MS);
                } catch (Throwable ignored) {
                }
            }
        }
    };

    private void evaluate() {
        if (!eligible()) return;

        boolean connected = connected();
        if (connected) {
            if (!lastConnected) log("sharing active again, retries stop (attempts=" + attempts + ")");
            lastConnected = true;
            everConnected = true;
            step = 0;
            attempts = 0;
            replayFailStreak = 0;
            nextAttemptAt = 0;
            return;
        }

        if (lastConnected) {
            log("sharing lost (bonded=" + bondedCount() + "), retries armed");
            lastConnected = false;
            step = 0;
            attempts = 0;
            nextAttemptAt = 0;
        }

        long now = android.os.SystemClock.elapsedRealtime();
        if (now < nextAttemptAt) return;

        int idx = Math.min(step, DELAYS.length - 1);
        nextAttemptAt = now + DELAYS[idx];
        step++;
        attempts++;

        boolean ok = replayDispatch();
        if (!ok) {
            triggerBrPreconnect();
        }
        replayFailStreak++;
        // 2026-11-21 v6: the FALLBACK self-restart was removed. Replaying ApiManager here proved to be
        // a client-side dead end (38 replays -> 0 lines in com.android.phone's VdfsServiceManager), and
        // auto-recovery is now handled by the root-side UI watchdog (zz_commshare_watchdog.sh).
        // This hook stays as a detector/logger only.
    }

    private static final String SELFKILL_TS = "selfkill.ts";

    private boolean selfKillAllowed() {
        long last = 0;
        try {
            File f = appCacheFile();
            if (f != null) {
                File ts = new File(f.getParentFile(), SELFKILL_TS);
                String s = readFile(ts);
                if (s != null) last = Long.parseLong(s.trim());
            }
        } catch (Throwable ignored) {
        }
        long now = System.currentTimeMillis();
        return last == 0 || now - last > SELF_KILL_COOLDOWN;
    }

    private void markSelfKill() {
        try {
            File f = appCacheFile();
            if (f == null) return;
            File ts = new File(f.getParentFile(), SELFKILL_TS);
            FileOutputStream os = new FileOutputStream(ts, false);
            os.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            os.close();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Replay "start commshare" through ConnCoworkStub.serviceDispatch(dispatchJson, IServiceCallback).
     *
     * v4 (progt/m2/direct_entry_findings.md §6A): ApiManager has no getInstance() and
     * getConnCoworkApi() is gated by a uid/pid whitelist (q7.h.d), so go through
     * ConnectCenterManager.getInstance() -> getApiManager() -> private field mConnCoworkApi.
     * ApiManager lives in ConnBase.apk too (classes2.dex is byte-identical to the UI dex),
     * so this works from the connbase process as well.
     */
    private boolean replayDispatch() {
        String json = cachedDispatch;
        if (json == null) json = loadPersisted();
        if (json == null) {
            if (diag++ % 6 == 0) log("attempt " + attempts + ": no cached dispatch yet (no UI click and no seed file)");
            return false;
        }
        try {
            Object stub = coworkStub();
            if (stub == null) {
                log("attempt " + attempts + ": mConnCoworkApi null");
                return false;
            }
            Object cb = cachedCallback;
            if (cb == null) cb = newCallbackProxy();
            XposedHelpers.callMethod(stub, "serviceDispatch", json, cb);
            log("attempt " + attempts + ": serviceDispatch replayed (" + json.length() + " chars, cb="
                    + (cachedCallback != null ? "real" : "proxy") + ")");
            return true;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            log("attempt " + attempts + " replay failed: " + c);
            return false;
        }
    }

    /** ConnectCenterManager.getInstance().getApiManager().mConnCoworkApi (bypasses the uid gate). */
    private Object coworkStub() {
        Class<?> ccm = XposedHelpers.findClass("com.vivo.connbase.connectcenter.ConnectCenterManager", loader);
        Object mgr = XposedHelpers.callStaticMethod(ccm, "getInstance");
        if (mgr == null) return null;
        Object api = XposedHelpers.callMethod(mgr, "getApiManager");
        if (api == null) return null;
        try {
            return XposedHelpers.getObjectField(api, "mConnCoworkApi");
        } catch (Throwable t) {
            // Field name may differ after an update; fall back to the gated getter.
            try {
                return XposedHelpers.callMethod(api, "getConnCoworkApi");
            } catch (Throwable t2) {
                log("coworkStub: field and getter both failed (" + t + " / " + t2 + ")");
                return null;
            }
        }
    }

    private Object newCallbackProxy() {
        final Class<?> iface = XposedHelpers.findClass(CLS_IFACE, loader);
        return Proxy.newProxyInstance(loader, new Class<?>[]{iface}, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method m, Object[] args) {
                String name = m.getName();
                log("dispatch callback " + name + (args != null && args.length > 0 ? " -> " + shortStr(args) : ""));
                if ("asBinder".equals(name)) return new android.os.Binder();
                Class<?> rt = m.getReturnType();
                if (rt == boolean.class) return Boolean.FALSE;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                if (rt == float.class) return 0f;
                if (rt == double.class) return 0d;
                return null;
            }
        });
    }

    private static String shortStr(Object[] args) {
        try {
            String s = String.valueOf(args[0]);
            return s.length() > 120 ? s.substring(0, 120) + "..." : s;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** v1 action: BR pre-connect (fallback when nothing is cached). */
    private void triggerBrPreconnect() {
        try {
            Class<?> acm = XposedHelpers.findClass(CLS_ACM, loader);
            Object mgr = XposedHelpers.callStaticMethod(acm, "i");
            if (mgr == null) return;
            boolean running = Boolean.TRUE.equals(XposedHelpers.callMethod(mgr, "k"));
            Object queue = XposedHelpers.getObjectField(mgr, "i");
            Object map = XposedHelpers.getObjectField(mgr, "j");
            int qs = queue instanceof Collection ? ((Collection<?>) queue).size() : -1;
            int ms = map instanceof Map ? ((Map<?, ?>) map).size() : -1;
            if (running || qs != 0 || ms != 0) return;
            XposedHelpers.callMethod(mgr, "r", false);
            log("attempt " + attempts + ": BR preconnect -> r(false)");
        } catch (Throwable t) {
            log("attempt " + attempts + " BR preconnect failed: " + t);
        }
    }

    // ---------------------------------------------------------------- state

    private boolean eligible() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                if (diag % 6 == 0) log("not eligible: bt off/null");
                return false;
            }
            PowerManager pm = powerManager();
            if (pm == null) return true;
            return pm.isInteractive();
        } catch (Throwable t) {
            log("eligible() failed: " + t);
            return false;
        }
    }

    private PowerManager powerManager() {
        try {
            Context ctx = currentContext();
            if (ctx != null) {
                Object s = ctx.getSystemService("power");
                if (s instanceof PowerManager) return (PowerManager) s;
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = XposedHelpers.findClass("android.app.ActivityThread", loader);
            Object thread = XposedHelpers.callStaticMethod(at, "currentActivityThread");
            Object ctx = XposedHelpers.callMethod(thread, "getSystemContext");
            Object s = XposedHelpers.callMethod(ctx, "getSystemService", "power");
            return s instanceof PowerManager ? (PowerManager) s : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private int bondedCount() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return 0;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            return bonded == null ? 0 : bonded.size();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Effective only when the BR session is CONNECTED and the virtual SIM is LOADED. */
    private boolean connected() {
        if (!brConnected()) return false;
        boolean sim = sharingActive();
        if (!sim && diag % 3 == 0) log("br connected but commshare not active (sim empty)");
        return sim;
    }

    private boolean sharingActive() {
        try {
            String s = (String) XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.os.SystemProperties", loader),
                    "get", "gsm.sim.state");
            return s != null && s.contains("LOADED");
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean brConnected() {
        try {
            // Cross-check: a stale BR session object can still report CONNECTED while BT is off.
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return false;
            Class<?> sm = XposedHelpers.findClass(CLS_SM, loader);
            Object mgr = XposedHelpers.callStaticMethod(sm, "l");
            Object list = XposedHelpers.callMethod(mgr, "e");
            if (!(list instanceof java.util.List)) return false;
            for (Object session : (java.util.List<?>) list) {
                if (session == null) continue;
                Object st = XposedHelpers.callMethod(session, "j");
                if (st != null && "CONNECTED".equals(String.valueOf(st))) return true;
            }
            return false;
        } catch (Throwable t) {
            log("brConnected() failed: " + t);
            return false;
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log("[CommReconnect] " + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i(TAG, s);
        } catch (Throwable ignored) {
        }
    }
}
