package com.tb710.fixall;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-20（logs\182）：小验证版"通道重连"。
 *
 * 背景：参考实现（另一款同厂平板）用 shim 换了 `BrSession`/`BrAutoConnectManager` 并新增
 * `com.hons.port.NativeReconnect`（有界退避重连）。他们的 connbase 是 3.1.3.5 且未混淆；
 * 我们是 3.1.0.1 且 `classicBluetooth` 下全被混淆成 a/b/c/d/e，反射名字一个都对不上，
 * 所以不能照搬，只能自己实现一个等价物。
 *
 * 本版只做最小验证：
 *  1) 记住 App 侧发起的 `VivoConnectService$Client.connect(...)`（按 service_id 存最近一次参数）
 *  2) 当 `handlerOnFinishConnect` 报告失败（status != 0 且 != 8）时，
 *     用记住的参数按 500ms / 1500ms / 4000ms 重试最多 3 次
 *  3) 只在 vdfs / handoff 相关 service 上生效
 * 目的：验证"读文件失败(-301)其实是通道掉了"这个假设 —— 若重连后能读，就补完整退避逻辑。
 */
public class ConnRetry implements IXposedHookLoadPackage {

    private static final String TAG = "[ConnRetry] ";
    private static final String PKG = "com.vivo.connbase";
    private static final long[] DELAYS = {500L, 1500L, 4000L};

    /** service_id -> 最近一次 connect 调用现场 */
    private static final Map<String, Object[]> LAST = new ConcurrentHashMap<>();
    /** service_id -> 已重试次数 */
    private static final Map<String, Integer> TRIES = new ConcurrentHashMap<>();

    private static Handler handler;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName) || !PKG.equals(lp.processName)) return;
        try {
            XposedHelpers.findAndHookMethod(PKG + ".VivoConnectService$Client", lp.classLoader, "connect",
                    android.os.Messenger.class, String.class, String.class, String.class,
                    XposedHelpers.findClass(PKG + ".IConnectionCallback", lp.classLoader),
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                String options = (String) p.args[3];
                                String service = serviceOf(options);
                                if (service == null || !interesting(service)) return;
                                LAST.put(service, new Object[]{
                                        p.thisObject,
                                        p.args[0], p.args[1], p.args[2], p.args[3], p.args[4]
                                });
                                TRIES.remove(service);
                                log("remember connect service=" + service);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("connect hook installed");
        } catch (Throwable t) {
            log("connect hook failed: " + t);
        }

        try {
            XposedHelpers.findAndHookMethod(PKG + ".VivoConnectService", lp.classLoader,
                    "handlerOnFinishConnect", int.class, String.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                int status = (Integer) p.args[0];
                                String service = argService(p.args);
                                if (service == null || !interesting(service)) return;
                                if (status == 0 || status == 8) {
                                    TRIES.remove(service);
                                    return;
                                }
                                log("finishConnect status=" + status + " service=" + service + " → schedule retry");
                                scheduleRetry(service);
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            log("finishConnect hook installed");
        } catch (Throwable t) {
            log("finishConnect hook failed: " + t);
        }
    }

    private static boolean interesting(String service) {
        return service != null && (service.contains("vdfs") || service.startsWith("com.vivo.handoff"));
    }

    private static String argService(Object[] args) {
        for (Object a : args) {
            if (a instanceof String && ((String) a).contains(".")) {
                String s = (String) a;
                if (interesting(s)) return s;
            }
        }
        return null;
    }

    private static String serviceOf(String options) {
        if (options == null) return null;
        int i = options.indexOf("\"service_id\"");
        if (i < 0) return null;
        int q1 = options.indexOf('"', options.indexOf(':', i) + 1);
        if (q1 < 0) return null;
        int q2 = options.indexOf('"', q1 + 1);
        if (q2 < 0) return null;
        return options.substring(q1 + 1, q2);
    }

    private static synchronized void scheduleRetry(final String service) {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        int done = TRIES.containsKey(service) ? TRIES.get(service) : 0;
        if (done >= DELAYS.length) {
            log("give up retrying " + service + " (已重试 " + done + " 次)");
            return;
        }
        TRIES.put(service, done + 1);
        long delay = DELAYS[done];
        log("retry#" + (done + 1) + " " + service + " in " + delay + "ms");
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                Object[] snap = LAST.get(service);
                if (snap == null) {
                    log("no saved connect for " + service);
                    return;
                }
                try {
                    Object client = snap[0];
                    XposedHelpers.callMethod(client, "connect", snap[1], snap[2], snap[3], snap[4], snap[5]);
                    log("re-connect issued " + service);
                } catch (Throwable t) {
                    log("re-connect failed " + t);
                }
            }
        }, delay);
    }

    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("ConnRetry", s);
        } catch (Throwable ignored) {
        }
    }
}
