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

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * RamText (2026-11-24) —— 「设置 → 关于平板电脑 → 运行内存」摘要文案改成「物理 + zram」。
 *
 * 定位结论（Settings.apk classes13.dex / res/NIZ.xml）：
 *   行 = com.vivo.settings.aboutphone.deviceinfo.VivoDeviceInfoLayout（自定义 View，不是 Preference），
 *   title  = VivoDeviceInfoRamController.getTitleResId() = 0x7f141ae2「运行内存」
 *   summary = VivoDeviceInfoBaseController.initRootView -> getSummary()
 *             -> getSummaryForCache() -> RmsServiceManager.getTotalSizeDesc()
 *             -> VivoSizeFormatter.formatFileSizeWithoutZero(ctx, getRamTotalSize())
 *   即「8 GB」这个字符串唯一出口就是 VivoDeviceInfoRamController#getSummaryForCache()（无参、返回 String），
 *   所以这里只 hook 该方法的返回值：不动资源、不动 RmsServiceManager / VivoSizeFormatter、不动 title。
 *
 * cfg 键（默认全关，写在 /data/local/tmp/lafix.cfg，改完跑 /data/local/tmp/cfg_install.sh）：
 *   ramtext=1            总开关（默认 0=不生效，保持原生「8 GB」）
 *   ramtextfmt=%s GB + %s GB              模板（物理, zram）——只给容量部分！
 *   ramtextfmt1=%s GB                     zram 读不到时的退化模板（只有一个 %s）
 *   ramtextphys=<int>    强制物理 GB（默认空；用于模拟 12 GB 机型测试）
 *   ramtextzram=<int>    强制 zram GB（默认空；两个都读不到时才需要）
 *   ramtextlog=1         打日志（LSPosed 日志，tag RamText）
 *
 * ⚠ 模板里不要再带「运行内存」后缀：这一行是 summary + title 两个 TextView 并排渲染的，
 *   title 本身就是「运行内存」（content-desc = "运行内存,<summary>"），
 *   后缀再加一次就会显示成「8 GB + 12 GB 运行内存 运行内存」。
 *
 * 取值：物理 = /proc/meminfo MemTotal（kB）→ GiB → 按标称容量档位 {2,3,4,6,8,12,16,24,32} 向上取档（7.40 GiB -> 8）
 *       zram = /proc/meminfo SwapTotal（kB）→ /1048576 四舍五入（12582908 kB -> 12）
 *       都读不到 -> 返回 null，保持原文案。
 */
public class RamText implements IXposedHookLoadPackage {

    private static final String TAG = "RamText";
    private static final String PKG_SETTINGS = "com.android.settings";

    private static final String CFG_TMP = "/data/local/tmp/lafix.cfg";
    /** settings 是 system_app(uid 1000)，读不到 /data/local/tmp/lafix.cfg（shell_data_file），读自己 data 下的副本。 */
    private static final String[] CFG_LOCAL = {
            "/data/data/com.android.settings/files/lafix.cfg",
            "/data/user/0/com.android.settings/files/lafix.cfg",
            "/data/user_de/0/com.android.settings/files/lafix.cfg",
    };
    private static final String LOG_PATH = "/data/data/com.android.settings/files/ramtext.log";

    /** 消费级机型的标称内存档位（GB）。MemTotal 只有 92%~97% 标称值，所以先四舍五入再向上贴档。 */
    private static final int[] STD_GB = {2, 3, 4, 6, 8, 12, 16, 24, 32};

    private static volatile String cfgUsed = "";
    private static volatile long cfgMtime = -1L;
    private static volatile Map<String, String> cfgMap = null;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG_SETTINGS.equals(lp.packageName)) {
            return;
        }
        // 注意：hook 本身无条件装（一次调用开销可忽略），真正的开关在 afterHookedMethod 里读
        // cfg ramtext —— 这样改 cfg 后只需 am force-stop com.android.settings，不必重装模块。
        // ramtext 默认 0 时直接 return，行为与原生完全一致。
        try {
            XposedHelpers.findAndHookMethod(
                    "com.vivo.settings.aboutphone.deviceinfo.VivoDeviceInfoRamController",
                    lp.classLoader, "getSummaryForCache",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Map<String, String> cc = cfg();
                                if (intOf(cc, "ramtext", 0) != 1) {
                                    return;
                                }
                                String s = compose(cc);
                                if (s == null || s.isEmpty()) {
                                    return;
                                }
                                if (intOf(cc, "ramtextlog", 0) == 1) {
                                    log("summary '" + p.getResult() + "' -> '" + s + "'");
                                }
                                p.setResult(s);
                            } catch (Throwable t) {
                                logX("afterHook err: " + t);
                            }
                        }
                    });
            if (intOf(cfg(), "ramtextlog", 0) == 1) {
                log("hook ok: VivoDeviceInfoRamController#getSummaryForCache, pid="
                        + android.os.Process.myPid() + ", cfg=" + cfgUsed);
            }
        } catch (Throwable t) {
            logX("hook FAILED: " + t);
        }
    }

    /** 生成「<物理> GB + <zram> GB 运行内存」；任何一个值取不到就返回 null（保持原生文案）。 */
    private static String compose(Map<String, String> c) {
        int phys = intOf(c, "ramtextphys", 0);
        if (phys <= 0) {
            long kb = meminfoKb("MemTotal");
            if (kb <= 0) {
                return null;
            }
            phys = nominalGb(kb);
            if (phys <= 0) {
                return null;
            }
        }
        int zram = intOf(c, "ramtextzram", 0);
        if (zram <= 0) {
            long sk = meminfoKb("SwapTotal");
            if (sk > 0) {
                zram = (int) Math.round(sk / 1048576.0);
            }
        }
        if (zram <= 0) {
            String f1 = strOf(c, "ramtextfmt1", "%s GB");
            return String.format(Locale.US, f1, phys);
        }
        String fmt = strOf(c, "ramtextfmt", "%s GB + %s GB");
        return String.format(Locale.US, fmt, phys, zram);
    }

    /** MemTotal/SwapTotal(kB) -> 标称 GB：先 GiB 四舍五入，再向上贴到最近的标称档位。 */
    private static int nominalGb(long kb) {
        int n = (int) Math.round(kb / 1048576.0);
        if (n <= 0) {
            return 0;
        }
        for (int s : STD_GB) {
            if (s == n) {
                return n;
            }
        }
        for (int s : STD_GB) {
            if (s > n) {
                return s;
            }
        }
        return n;
    }

    private static long meminfoKb(String key) {
        InputStream in = null;
        BufferedReader br = null;
        try {
            in = new FileInputStream("/proc/meminfo");
            br = new BufferedReader(new InputStreamReader(in, "UTF-8"), 4096);
            String line;
            String pfx = key + ":";
            while ((line = br.readLine()) != null) {
                if (!line.startsWith(pfx)) {
                    continue;
                }
                String rest = line.substring(pfx.length()).trim();
                StringBuilder num = new StringBuilder();
                for (int i = 0; i < rest.length(); i++) {
                    char ch = rest.charAt(i);
                    if (ch >= '0' && ch <= '9') {
                        num.append(ch);
                    } else {
                        break;
                    }
                }
                if (num.length() == 0) {
                    return -1;
                }
                return Long.parseLong(num.toString());
            }
            return -1;
        } catch (Throwable t) {
            return -1;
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
    }

    // ---------------- cfg ----------------

    private static Map<String, String> cfg() {
        String path = pickCfgPath();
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
                // 刷机种子 cfg 带 UTF-8 BOM 时首行键会变成 "\uFEFFkey"
                while (!line.isEmpty()
                        && (line.charAt(0) == '\uFEFF' || line.charAt(0) == '\u200B')) {
                    line = line.substring(1);
                }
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

    private static String pickCfgPath() {
        for (String p : CFG_LOCAL) {
            try {
                if (new File(p).isFile()) {
                    return p;
                }
            } catch (Throwable ignored) {
            }
        }
        return CFG_TMP;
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

    private static String strOf(Map<String, String> m, String k, String def) {
        try {
            String s = m.get(k);
            if (s == null || s.isEmpty()) {
                return def;
            }
            return s;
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
            w = new OutputStreamWriter(new FileOutputStream(LOG_PATH, true), "UTF-8");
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

    private static String stamp() {
        try {
            return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        } catch (Throwable t) {
            return "?";
        }
    }
}
