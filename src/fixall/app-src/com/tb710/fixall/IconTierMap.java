package com.tb710.fixall;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import android.content.ContentResolver;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * IconTierMap (2026-11-24) -- 方案 A：「开放档」写入映射为「圆润档」。
 *
 * 背景：launcher 桌面/Dock 图标由它自己的混淆管线（w8/i.z、a8/f.L、a8/b.U、
 * IconManager.getExploreHotspotIcon）产出，既不读主题 style 目录，也不重建 mask，
 * 所以只改 style 配置或事后改 settings 值都不会重画图标。唯一已验证正常的路径是
 * 「圆润档」= theme_icons_style_explore=2 + explore_launcher_icons_radius_style=2。
 *
 * 做法：在写入侧（Settings.Global/System.putInt 的 before）把「开放档」的写入改写掉：
 *   theme_icons_style_explore          4 -> 2
 *   explore_launcher_icons_radius_style 0 -> 2
 * 其它键、其它值一律不动。于是用户选「开放」时落库就是 2/2，launcher 走圆润档那条路。
 *
 * 作用域（本模块 LSP 作用域已包含）：com.android.settings、com.bbk.launcher2、com.android.systemui
 *
 * cfg 键（模板 /data/local/tmp/lafix.cfg，改完跑 /data/local/tmp/cfg_install.sh）：
 *   tiermap=1     总开关（默认 1 = 生效；0 = 完全不动，行为与原生一致）
 *   tiermaplog=0  逐条映射日志（默认 0 = 只记 hook 安装）
 * 读不到 cfg 时按默认值（tiermap=1 / tiermaplog=0）走。
 *
 * 注意：shell 直接 `settings put` 走的是 settings 二进制 + SettingsProvider 进程，
 * 不经过本 hook（所以反证 tiermap=0 时用 UI 切档即可看到 4/0）。
 */
public class IconTierMap implements IXposedHookLoadPackage {

    private static final String TAG = "IconTierMap";

    private static final String KEY_STYLE = "theme_icons_style_explore";
    private static final String KEY_RADIUS = "explore_launcher_icons_radius_style";

    /** 开放档 -> 圆润档 的落库值 */
    private static final int STYLE_OPEN = 4;
    private static final int STYLE_ROUND = 2;
    private static final int RADIUS_OPEN = 0;
    private static final int RADIUS_ROUND = 2;

    private static final String CFG_TMP = "/data/local/tmp/lafix.cfg";

    private static volatile String cfgUsed = "";
    private static volatile long cfgMtime = -1L;
    private static volatile Map<String, String> cfgMap = null;

    /** 当前进程（用于 cfg 副本与日志路径） */
    private static volatile String curPkg = "";

    /** 解析出的日志路径（每进程一次） */
    private static volatile String logPath = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            String pkg = lp == null ? null : lp.packageName;
            if (!isTarget(pkg)) {
                return;
            }
            curPkg = pkg;
            hookPut("android.provider.Settings$Global", lp.classLoader);
            hookPut("android.provider.Settings$System", lp.classLoader);
            logX("hooks installed in " + pkg + " (pid " + android.os.Process.myPid()
                    + ", tiermap=" + intOf(cfg(), "tiermap", 1)
                    + ", cfg=" + cfgUsed + ")");
            if (intOf(cfg(), "tiermaplog", 0) == 1) {
                log("HOOKS installed in " + pkg + " pid=" + android.os.Process.myPid()
                        + " tiermap=" + intOf(cfg(), "tiermap", 1) + " cfg=" + cfgUsed
                        + " log=" + logTarget());
            }
            if ("com.android.settings".equals(pkg)) {
                maybeSelfTest();
            }
        } catch (Throwable t) {
            logX("handleLoadPackage err: " + t);
        }
    }

    // ---------------- self test (diagnostic, cfg tiermaptest=1, default 0) ----------------

    /**
     * 自检：在 settings 进程内用官方 API 写一次「开放档」（4/0），再读回实际落库值。
     * 走的就是普通 App 的 Settings.System/Global.putInt 路径，所以能端到端证明 hook 生效。
     * 只在 cfg tiermaptest=1 时跑一次（每个 settings 进程一次），结果写 tiermap.log。
     */
    private static void maybeSelfTest() {
        try {
            if (intOf(cfg(), "tiermaptest", 0) != 1) {
                return;
            }
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        android.content.Context app = null;
                        for (int i = 0; i < 60; i++) {
                            app = currentApp();
                            if (app != null) {
                                break;
                            }
                            Thread.sleep(500L);
                        }
                        if (app == null) {
                            log("SELFTEST no Application context");
                            return;
                        }
                        android.content.ContentResolver cr = app.getContentResolver();
                        log("SELFTEST before: style(system)="
                                + android.provider.Settings.System.getInt(cr, KEY_STYLE, -1)
                                + " radius(global)="
                                + android.provider.Settings.Global.getInt(cr, KEY_RADIUS, -1)
                                + " tiermap=" + intOf(cfg(), "tiermap", 1));
                        android.provider.Settings.System.putInt(cr, KEY_STYLE, STYLE_OPEN);
                        android.provider.Settings.Global.putInt(cr, KEY_RADIUS, RADIUS_OPEN);
                        Thread.sleep(800L);
                        log("SELFTEST after: style(system)="
                                + android.provider.Settings.System.getInt(cr, KEY_STYLE, -1)
                                + " style(global)="
                                + android.provider.Settings.Global.getInt(cr, KEY_STYLE, -1)
                                + " radius(system)="
                                + android.provider.Settings.System.getInt(cr, KEY_RADIUS, -1)
                                + " radius(global)="
                                + android.provider.Settings.Global.getInt(cr, KEY_RADIUS, -1));
                    } catch (Throwable t) {
                        log("SELFTEST err: " + t);
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            logX("self-test thread started (tiermaptest=1)");
        } catch (Throwable t) {
            logX("selftest spawn err: " + t);
        }
    }

    private static android.content.Context currentApp() {
        try {
            Class<?> at = XposedHelpers.findClass("android.app.ActivityThread", null);
            Object o = XposedHelpers.callStaticMethod(at, "currentApplication");
            return (android.content.Context) o;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isTarget(String pkg) {
        return "com.android.settings".equals(pkg)
                || "com.bbk.launcher2".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "com.vivo.settings".equals(pkg);
    }

    // ---------------- hooks ----------------

    private static void hookPut(String clsName, ClassLoader cl) {
        try {
            Class<?> c = XposedHelpers.findClass(clsName, cl);
            XC_MethodHook h = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        remap(p);
                    } catch (Throwable t) {
                        logX("remap err: " + t);
                    }
                }
            };
            // putInt(ContentResolver, String, int)
            XposedHelpers.findAndHookMethod(c, "putInt",
                    ContentResolver.class, String.class, int.class, h);
            // putString(ContentResolver, String, String)：同键同值时一并映射（有些写入方用字符串）
            XposedHelpers.findAndHookMethod(c, "putString",
                    ContentResolver.class, String.class, String.class, h);
            logX("hooked " + clsName + ".putInt/putString");
        } catch (Throwable t) {
            logX("hook " + clsName + " FAILED: " + t);
        }
    }

    private static void remap(XC_MethodHook.MethodHookParam p) {
        if (p.args == null || p.args.length < 3) {
            return;
        }
        Object oName = p.args[1];
        if (!(oName instanceof String)) {
            return;
        }
        String name = (String) oName;
        boolean style = KEY_STYLE.equals(name);
        boolean radius = KEY_RADIUS.equals(name);
        if (!style && !radius) {
            return;
        }
        if (intOf(cfg(), "tiermap", 1) != 1) {
            if (intOf(cfg(), "tiermaplog", 0) == 1) {
                log(name + ": " + p.args[2] + " (unchanged, tiermap=0)");
            }
            return;
        }
        Object oVal = p.args[2];
        boolean dbg = intOf(cfg(), "tiermaplog", 0) == 1;
        if (oVal instanceof Integer) {
            int v = ((Integer) oVal).intValue();
            int want = style ? (v == STYLE_OPEN ? STYLE_ROUND : v)
                    : (v == RADIUS_OPEN ? RADIUS_ROUND : v);
            if (want != v) {
                p.args[2] = Integer.valueOf(want);
                if (dbg) {
                    log(name + ": " + v + " -> " + want);
                }
            } else if (dbg) {
                log(name + ": " + v + " (not mapped)");
            }
            return;
        }
        if (oVal instanceof String) {
            String s = ((String) oVal).trim();
            int v;
            try {
                v = Integer.parseInt(s);
            } catch (Throwable t) {
                return;
            }
            int want = style ? (v == STYLE_OPEN ? STYLE_ROUND : v)
                    : (v == RADIUS_OPEN ? RADIUS_ROUND : v);
            if (want != v) {
                p.args[2] = String.valueOf(want);
                if (dbg) {
                    log(name + ": '" + s + "' -> '" + want + "'");
                }
            } else if (dbg) {
                log(name + ": '" + s + "' (not mapped)");
            }
        }
    }

    // ---------------- cfg ----------------

    private static String cfgPath() {
        String pkg = curPkg;
        if (pkg != null && !pkg.isEmpty()) {
            String[] c = {
                    "/data/data/" + pkg + "/files/lafix.cfg",
                    "/data/user/0/" + pkg + "/files/lafix.cfg",
                    "/data/user_de/0/" + pkg + "/files/lafix.cfg",
            };
            for (String p : c) {
                try {
                    if (new File(p).isFile()) {
                        return p;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return CFG_TMP;
    }

    private static Map<String, String> cfg() {
        String path = cfgPath();
        File f = new File(path);
        long m = f.isFile() ? f.lastModified() : -1L;
        if (m == cfgMtime && path.equals(cfgUsed) && cfgMap != null) {
            return cfgMap;
        }
        Map<String, String> map = new HashMap<String, String>();
        InputStream in = null;
        BufferedReader br = null;
        try {
            in = new FileInputStream(f);
            br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 4096);
            String line;
            while ((line = br.readLine()) != null) {
                line = stripBom(line);
                int i = line.indexOf('=');
                if (i <= 0) {
                    continue;
                }
                String k = line.substring(0, i).trim();
                String v = line.substring(i + 1).trim();
                if (!k.isEmpty()) {
                    map.put(k, v);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (br != null) br.close();
            } catch (Throwable ignored) {
            }
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
        cfgUsed = path;
        cfgMtime = m;
        cfgMap = map;
        return map;
    }

    /** 刷机种子 cfg 带 UTF-8 BOM 时首行键会变成 "\uFEFFkey"，这里统一剥掉 */
    private static String stripBom(String s) {
        if (s == null) {
            return null;
        }
        int i = 0;
        while (i < s.length() && (s.charAt(i) == '\uFEFF' || s.charAt(i) == '\u200B')) {
            i++;
        }
        return (i == 0) ? s : s.substring(i).trim();
    }

    private static int intOf(Map<String, String> m, String k, int def) {
        try {
            String s = m.get(k);
            if (s == null || s.isEmpty()) {
                return def;
            }
            return Integer.parseInt(s.trim());
        } catch (Throwable t) {
            return def;
        }
    }

    // ---------------- log ----------------

    private static void logX(String msg) {
        try {
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }

    private static void log(String msg) {
        logX(msg);
        String line = stamp() + " " + msg;
        OutputStreamWriter w = null;
        try {
            String p = logTarget();
            if (p == null) {
                return;
            }
            w = new OutputStreamWriter(new FileOutputStream(p, true), "UTF-8");
            w.write(line);
            w.write('\n');
        } catch (Throwable ignored) {
        } finally {
            try {
                if (w != null) w.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 日志落盘路径。两个坑：
     *  1) com.android.settings 只有 DE 存储（/data/user/0/com.android.settings 不存在）；
     *  2) cfg_install.sh 会用 root 建出 /data/data/<pkg>/files（属主 root），app 写不进去。
     * 所以按 DE → CE → /data/data → /data/local/tmp 顺序做"能真的 append 打开"探测。
     */
    private static String logTarget() {
        String cached = logPath;
        if (cached != null) {
            return cached;
        }
        String pkg = curPkg;
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        String[] cand = {
                "/data/user_de/0/" + pkg + "/files/tiermap.log",
                "/data/user/0/" + pkg + "/files/tiermap.log",
                "/data/data/" + pkg + "/files/tiermap.log",
                "/data/local/tmp/tiermap_" + pkg + ".log",
        };
        for (String c : cand) {
            try {
                File f = new File(c);
                File d = f.getParentFile();
                if (d == null || !d.isDirectory()) {
                    continue;
                }
                FileOutputStream probe = new FileOutputStream(f, true);
                probe.close();
                logPath = c;
                return c;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String stamp() {
        try {
            return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        } catch (Throwable t) {
            return "?";
        }
    }
}
