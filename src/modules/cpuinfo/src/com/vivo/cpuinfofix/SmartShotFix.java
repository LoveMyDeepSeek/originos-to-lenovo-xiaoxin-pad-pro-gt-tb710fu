package com.vivo.cpuinfofix;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 「三指下滑截屏会存两张图」的修复（2026-11-06）。
 *
 * 根因（LSPosed 实测，21:28 抓到）：**一次三指下滑，框架给 SmartShot 发了两次截图请求**
 *   SVC.t source=99 (x2) -> c1.p0 traceId=6b5a... / 0f85... -> 两次保存
 * source=99 是 vivo 三指手势专用的 source；音量减+电源键（source=98）、UI 截屏按钮（source=1）
 * 都只发一次。佐证：两张图 SubSecTime 差 ~100ms、像素逐点相同。
 * 次要防线：万一同一个 traceId 的保存任务被跑两次（历史上出现过 ImageUniqueID 相同的重图对），
 *   在 c1.p0 上按 traceId 再去一次重。
 *
 * 修法：只在 com.vivo.smartshot 进程里做「同 source + 时间窗」去重，不碰 /system、不碰别的包。
 *
 * 配置 /data/local/tmp/smartshot.cfg（改完 force-stop com.vivo.smartshot 即生效）：
 *   off=1        关掉整个修复
 *   window=800   同一 source 的请求去重时间窗（毫秒）
 *   savewindow=3000  同一 traceId 的保存去重时间窗（毫秒）
 *   debug=1      写诊断日志到 /data/user_de/0/com.vivo.smartshot/smartshot_hook.log
 */
public class SmartShotFix implements IXposedHookLoadPackage {

    private static final String TAG = "SmartShotFix";
    private static final String PKG = "com.vivo.smartshot";
    private static final String CFG_PATH = "/data/local/tmp/smartshot.cfg";

    private static final Object LOCK = new Object();

    private static int lastSource = Integer.MIN_VALUE;
    private static long lastSourceAt;
    private static String lastTraceId;
    private static long lastTraceAt;

    private static boolean debug;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) {
            return;
        }
        Map<String, String> cfg = readCfg();
        if ("1".equals(cfg.get("off"))) {
            log("off=1, skip");
            return;
        }
        debug = "1".equals(cfg.get("debug"));
        final long window = parseLong(cfg.get("window"), 800L);
        final long saveWindow = parseLong(cfg.get("savewindow"), 3000L);
        log("=== smartshot loaded proc=" + lp.processName
                + " window=" + window + " saveWindow=" + saveWindow + " debug=" + debug);
        hookTakeScreenshotService(lp.classLoader, window);
        hookController(lp.classLoader, saveWindow);
    }

    /**
     * 第一道：同 source 的重复截图请求，直接丢掉。
     * 一次请求的 traceId 是新的；框架因为三指手势重复派发时会连着来两条，实测只差 4~14ms。
     */
    private void hookTakeScreenshotService(ClassLoader cl, final long window) {
        try {
            Class<?> c = XposedHelpers.findClass(
                    "com.vivo.smartshot.screenshot.TakeScreenshotService", cl);
            XposedBridge.hookAllMethods(c, "t", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object req = p.args != null && p.args.length > 0 ? p.args[0] : null;
                        if (req == null) {
                            return;
                        }
                        int source = (Integer) XposedHelpers.callMethod(req, "getSource");
                        long now = System.currentTimeMillis();
                        synchronized (LOCK) {
                            long dt = now - lastSourceAt;
                            if (source == lastSource && dt >= 0 && dt < window) {
                                log("SVC.t DEDUP source=" + source + " dt=" + dt + "ms -> drop");
                                p.setResult(null);
                                return;
                            }
                            lastSource = source;
                            lastSourceAt = now;
                        }
                        log("SVC.t source=" + source + " type="
                                + XposedHelpers.callMethod(req, "getType") + " -> accept");
                    } catch (Throwable t) {
                        log("SVC.t err " + t);
                    }
                }
            });
            log("hooked TakeScreenshotService#t");
        } catch (Throwable t) {
            log("hook TakeScreenshotService#t FAILED " + t);
        }
    }

    /** 第二道：同一个 traceId 的保存任务只放行一次。 */
    private void hookController(ClassLoader cl, final long saveWindow) {
        try {
            Class<?> c = XposedHelpers.findClass("com.vivo.smartshot.screenshot.c1", cl);
            XposedBridge.hookAllMethods(c, "p0", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object a = p.args[0];
                        String trace = String.valueOf(XposedHelpers.callMethod(a, "n"));
                        long now = System.currentTimeMillis();
                        synchronized (LOCK) {
                            long dt = now - lastTraceAt;
                            if (trace.equals(lastTraceId) && dt >= 0 && dt < saveWindow) {
                                log("C1.p0 DEDUP traceId=" + trace + " dt=" + dt + "ms -> drop");
                                p.setResult(null);
                                return;
                            }
                            lastTraceId = trace;
                            lastTraceAt = now;
                        }
                        log("C1.p0 traceId=" + trace + " -> accept");
                    } catch (Throwable t) {
                        log("C1.p0 err " + t);
                    }
                }
            });
            log("hooked c1#p0");
        } catch (Throwable t) {
            log("hook c1#p0 FAILED " + t);
        }
    }

    private static long parseLong(String s, long def) {
        if (s == null) {
            return def;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static Map<String, String> readCfg() {
        Map<String, String> m = new HashMap<String, String>();
        File f = new File(CFG_PATH);
        if (!f.exists()) {
            return m;
        }
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String s;
            while ((s = br.readLine()) != null) {
                s = s.trim();
                if (s.isEmpty() || s.startsWith("#")) {
                    continue;
                }
                int i = s.indexOf('=');
                if (i > 0) {
                    m.put(s.substring(0, i).trim(), s.substring(i + 1).trim());
                }
            }
        } catch (Throwable t) {
            log("cfg read failed " + t);
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return m;
    }

    private static final String LOG_PATH = "/data/user_de/0/com.vivo.smartshot/smartshot_hook.log";
    private static String sLogPath;

    private static void log(String s) {
        if (!debug) {
            return;
        }
        XposedBridge.log(TAG + ": " + s);
        try {
            android.util.Log.i(TAG, s);
        } catch (Throwable ignored) {
        }
        synchronized (LOCK) {
            try {
                String path = sLogPath == null ? LOG_PATH : sLogPath;
                File f = new File(path);
                if (f.length() > 4 * 1024 * 1024) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                java.io.FileOutputStream fos = new java.io.FileOutputStream(f, true);
                String line = java.text.SimpleDateFormat.getInstance().format(new java.util.Date())
                        + " [" + android.os.Process.myPid() + ":" + Thread.currentThread().getName() + "] "
                        + s + "\n";
                fos.write(line.getBytes("UTF-8"));
                fos.flush();
                fos.close();
                sLogPath = path;
            } catch (Throwable ignored) {
            }
        }
    }
}
