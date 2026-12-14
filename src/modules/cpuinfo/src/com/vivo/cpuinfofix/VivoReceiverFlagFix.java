package com.vivo.cpuinfofix;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 「vivo App 一开就崩：registerReceiver 缺 RECEIVER_EXPORTED」的通用修复（2026-11-06）。
 *
 * 根因：Android 16（SDK 36）对 targetSdk >= 34 的 App 强制要求
 *   Context.registerReceiver(receiver, filter) 必须带 RECEIVER_EXPORTED / RECEIVER_NOT_EXPORTED。
 *   vivo 自家的 AiSdk 还是老写法：
 *     com.vivo.aisdk.DomainHelper.init() -> registerReceiver(receiver, filter)   // flags = 0
 *   系统抛 SecurityException（"One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED should be specified..."）。
 *   这个异常跑在 AiSdk-InitThread 上，没人 catch => 整个进程被杀。
 *   已见：com.vivo.hiboard（负一屏，滑出来就崩、桌面弹回主页）、
 *         com.vivo.fuelsummary（其进程名是 com.vivo.daemonService）。
 *
 * 修法：在目标进程里 hook android.app.ContextImpl#registerReceiverInternal（flags 是第 7 个参数），
 *   当 (flags & 6) == 0（即 EXPORTED / NOT_EXPORTED 都没给）时补上 RECEIVER_EXPORTED(0x2)。
 *   只加 flag、不改调用方逻辑，domain sync 功能保留；不碰 /system、不碰 APK。
 *
 * 配置 /data/local/tmp/receiverfix.cfg（改完 force-stop 目标进程即生效）：
 *   off=1                       关掉本修复
 *   debug=1                     把每次补 flag 的详细日志写文件
 *   pkgs=a.b,c.d                覆盖目标包名列表（默认见 DEFAULT_PKGS）
 * 日志：/data/user_de/0/<包名>/receiverfix_hook.log（debug=1 或首次装载时写）
 */
public class VivoReceiverFlagFix implements IXposedHookLoadPackage {

    private static final String TAG = "VivoReceiverFlagFix";
    private static final String CFG_PATH = "/data/local/tmp/receiverfix.cfg";

    /** 目前已知会踩这条新规的 vivo 包（进程名 com.vivo.daemonService 属于 fuelsummary）。 */
    private static final String[] DEFAULT_PKGS = {
            "com.vivo.hiboard",
            "com.vivo.fuelsummary",
            "com.vivo.daemonService",
            // 「vivo官网 / vivo.com」v13.7.7.3：com.vivo.vcodeimpl.TrackerConfigImpl.init()
            // 在 TrackerCore-1 线程里 registerReceiver(…, {com.vivo.domainsync.action.DOMAINS_UPDATE})
            // 不带 flags ⇒ 开机 0.9 s 后进程被杀（闪退）。见 logs\178。
            "com.vivo.space"
    };

    private static final Object LOCK = new Object();
    private static boolean debug;
    private static String logPath;
    private static int patchCount;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        Map<String, String> cfg = readCfg();
        if ("1".equals(cfg.get("off"))) {
            return;
        }
        if (!isTarget(lp.packageName, cfg)) {
            return;
        }
        debug = "1".equals(cfg.get("debug"));
        logPath = "/data/user_de/0/" + lp.packageName + "/receiverfix_hook.log";
        patchCount = 0;
        log("=== loaded pkg=" + lp.packageName + " proc=" + lp.processName + " debug=" + debug);
        try {
            Class<?> ctxImpl = XposedHelpers.findClass("android.app.ContextImpl", lp.classLoader);
            XposedBridge.hookAllMethods(ctxImpl, "registerReceiverInternal", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object[] a = p.args;
                        // (receiver, userId, filter, broadcastPermission, scheduler, context, flags)
                        if (a == null || a.length != 7 || !(a[6] instanceof Integer)) {
                            return;
                        }
                        int flags = (Integer) a[6];
                        if ((flags & 6) != 0) {
                            // 已经带了 EXPORTED(0x2) 或 NOT_EXPORTED(0x4)，不用动
                            if (debug) {
                                log("skip flags=" + flags + " " + actions(a[2]));
                            }
                            return;
                        }
                        int newFlags = flags | 0x2; // Context.RECEIVER_EXPORTED
                        a[6] = Integer.valueOf(newFlags);
                        patchCount++;
                        if (debug || patchCount <= 10) {
                            log("PATCH flags " + flags + " -> " + newFlags + " " + actions(a[2]));
                        }
                    } catch (Throwable t) {
                        log("patch err " + t);
                    }
                }
            });
            log("hooked android.app.ContextImpl#registerReceiverInternal");
        } catch (Throwable t) {
            log("hook FAILED " + t);
        }
    }

    private static boolean isTarget(String pkg, Map<String, String> cfg) {
        String custom = cfg.get("pkgs");
        if (custom != null && !custom.trim().isEmpty()) {
            for (String s : custom.split(",")) {
                if (s.trim().equals(pkg)) {
                    return true;
                }
            }
            return false;
        }
        for (String s : DEFAULT_PKGS) {
            if (s.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /** 把 IntentFilter 的 action 拼成一行，便于确认打中的是 com.vivo.domainsync.action.DOMAINS_UPDATE。 */
    private static String actions(Object filter) {
        if (filter == null) {
            return "actions=?";
        }
        try {
            int n = (Integer) XposedHelpers.callMethod(filter, "countActions");
            StringBuilder sb = new StringBuilder("actions=[");
            for (int i = 0; i < n && i < 8; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(XposedHelpers.callMethod(filter, "getAction", i));
            }
            sb.append(']');
            return sb.toString();
        } catch (Throwable t) {
            return "actions=?(" + t.getClass().getSimpleName() + ")";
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

    private static void log(String s) {
        String line = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                .format(new java.util.Date())
                + " [" + android.os.Process.myPid() + ":" + Thread.currentThread().getName() + "] "
                + s + "\n";
        try {
            XposedBridge.log(TAG + ": " + s);
        } catch (Throwable ignored) {
        }
        try {
            android.util.Log.i(TAG, s);
        } catch (Throwable ignored) {
        }
        synchronized (LOCK) {
            try {
                String path = logPath;
                if (path == null) {
                    path = "/data/local/tmp/receiverfix_hook.log";
                }
                File f = new File(path);
                if (f.length() > 512 * 1024) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                FileOutputStream fos = new FileOutputStream(f, true);
                fos.write(line.getBytes("UTF-8"));
                fos.flush();
                fos.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
