package com.vivo.cpuinfofix;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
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
 * 「关于平板电脑 → 处理器」显示 "null GHz 骁龙 null %sGHz" 的修复（2026-11-06）。
 *
 * 根因：Settings 里
 *   com.vivo.settings.aboutphone.deviceinfo.VivoDeviceInfoCpuController#getCpuInfo()
 * 从 android.util.FtCpuInfo 取值，而 FtCpuInfo 把活交给
 *   FrameworkAdapterFactory.getFrameworkAdapterFactory().getCpuInfoImpl()
 * 这个 vivo 适配器（vendor 侧）在本移植机上返回空/0：
 *   getDisplayMaxCpuRate() -> null、getCpuModel() -> "骁龙 null"、getCPUCoreNumber() -> 0
 *   （0 核落到 R.string.cpu_info_single_core = "%sGHz"，而代码是字符串拼接不是 format，
 *     所以尾部的 "%sGHz" 原样显示出来）
 *
 * 修法：不改 /system（坑 #37 会被 vivo 完整性检查拦），只在 Settings 进程里把
 * getCpuInfo() 的返回值换掉。默认值按当前设备真实硬件动态计算。
 *
 * 可调（可选配置文件，改完 force-stop com.android.settings 即生效）：
 *   /data/local/tmp/cpuinfo.cfg   或   /data/system/cpuinfo.cfg
 *     off=1            关掉本修复
 *     text=...         直接指定处理器那行文字（覆盖自动计算）
 *     devicemodel=...  机型名（默认值见 DEFAULT_DEVICE_MODEL；写空串=不伪造）
 *     extra=0          不 hook FtCpuInfo 的三个静态取值（默认 1）
 *     model=...        覆盖 CPU 型号名（默认按 ro.soc.model 映射）
 */
public class CpuInfoFix implements IXposedHookLoadPackage {

    private static final String TAG = "CpuInfoFix";
    private static final String PKG_SETTINGS = "com.android.settings";
    private static final String CTRL = "com.vivo.settings.aboutphone.deviceinfo.VivoDeviceInfoCpuController";
    /** 「关于平板电脑」顶部、logo 下面那行型号（原为空） */
    private static final String CTRL_PRODUCT_MODEL =
            "com.vivo.settings.aboutphone.deviceinfo.VivoDeviceInfoProductModelController";
    // 注：「版本信息 → 型号」走 VivoAboutPhoneDeviceModelController，机主要求**保持设备真实型号**，不 hook。
    /** 默认机型名；cfg 里 devicemodel= 可覆盖，写空串则不伪造 */
    private static final String DEFAULT_DEVICE_MODEL = "Generic Pad Pro"; // 可配置为任意目标机型
    private static final String[] CFG_PATHS = {
            "/data/local/tmp/cpuinfo.cfg",
            "/data/system/cpuinfo.cfg"
    };
    private static final String[] CPU_DIRS = {
            "/sys/devices/system/cpu/cpufreq"
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG_SETTINGS.equals(lp.packageName)) {
            return;
        }
        Map<String, String> cfg = readCfg();
        if ("1".equals(cfg.get("off"))) {
            log("off=1, skip");
            return;
        }
        String text = cfg.get("text");
        if (text == null || text.isEmpty()) {
            text = buildText(cfg);
        }
        log("=== loaded, summary -> \"" + text + "\"");
        try {
            XposedHelpers.findAndHookMethod(CTRL, lp.classLoader, "getCpuInfo",
                    XC_MethodReplacement.returnConstant(text));
            log("hooked " + CTRL + "#getCpuInfo");
        } catch (Throwable t) {
            log("hook getCpuInfo FAILED: " + t);
        }
        hookDeviceModel(lp.classLoader, cfg);
        if ("0".equals(cfg.get("extra"))) {
            return;
        }
        hookFtCpuInfo(lp.classLoader, text, cfg);
    }

    /**
     * 「关于平板电脑」顶部那行型号（原来是空白）。
     * 只改这一处显示；**「版本信息 → 型号」保持设备真实值，不伪装**。
     * 也不动 ro.product.model / Build.MODEL（系统级改名会影响 ZUI 相机的 res/Wi.json 机型分支等）。
     */
    private void hookDeviceModel(ClassLoader cl, Map<String, String> cfg) {
        String dm = cfg.get("devicemodel");
        if (dm == null) {
            dm = DEFAULT_DEVICE_MODEL;
        }
        dm = dm.trim();
        if (dm.isEmpty()) {
            log("devicemodel empty -> keep original");
            return;
        }
        final String model = dm;
        try {
            XposedHelpers.findAndHookMethod(CTRL_PRODUCT_MODEL, cl, "getSummaryForCache",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            p.setResult(model);
                        }
                    });
            // getPublicityName() 会把品牌前缀吃掉、只留型号后缀（并尝试画品牌 logo，
            // 但本机没有那个 logo 资源，结果是纯文字 "Pad7 Pro"）。这里让它原样输出完整机型名。
            XposedHelpers.findAndHookMethod(CTRL_PRODUCT_MODEL, cl, "getPublicityName",
                    String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            p.setResult(model);
                        }
                    });
            log("hooked product model summary -> " + model);
        } catch (Throwable t) {
            log("hook product model FAILED: " + t);
        }
    }

    /**
     * 顺带把 framework 侧 FtCpuInfo 的三个取值也改对：
     * 其它用到 CPU 信息的 Settings 子页（如「状态信息」）也能拿到真值。
     */
    private void hookFtCpuInfo(ClassLoader cl, String summary, Map<String, String> cfg) {
        final String model = cfg.get("model") != null && !cfg.get("model").isEmpty()
                ? cfg.get("model") : socModelName();
        final String rate = cpuRate();
        final Integer cores = cpuCoreCount();
        try {
            Class<?> ft = XposedHelpers.findClass("android.util.FtCpuInfo", cl);
            XposedBridge.hookAllMethods(ft, "getCpuModel", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(model);
                }
            });
            XposedBridge.hookAllMethods(ft, "getDisplayMaxCpuRate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    p.setResult(rate);
                }
            });
            XposedBridge.hookAllMethods(ft, "getCPUCoreNumber", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (cores != null && cores > 0) {
                        p.setResult(cores);
                    }
                }
            });
            log("hooked FtCpuInfo (model=" + model + " rate=" + rate + " cores=" + cores + ")");
        } catch (Throwable t) {
            log("hook FtCpuInfo failed: " + t);
        }
    }

    /** "3.3 GHz 第三代骁龙8 六核" */
    private static String buildText(Map<String, String> cfg) {
        String model = cfg.get("model");
        if (model == null || model.isEmpty()) {
            model = socModelName();
        }
        StringBuilder sb = new StringBuilder();
        String rate = cpuRate();
        if (rate != null && !rate.isEmpty()) {
            sb.append(rate).append(" GHz ");
        }
        sb.append(model);
        Integer cores = cpuCoreCount();
        String coreText = coreName(cores == null ? 0 : cores);
        if (!coreText.isEmpty()) {
            sb.append(' ').append(coreText);
        }
        return sb.toString();
    }

    private static String coreName(int n) {
        switch (n) {
            case 1:
                return "单核";
            case 2:
                return "双核";
            case 4:
                return "四核";
            case 6:
                return "六核";
            case 8:
                return "八核";
            default:
                return "";
        }
    }

    /** 取所有 policy 里最高的 cpuinfo_max_freq，kHz -> "3.3" */
    private static String cpuRate() {
        long max = 0;
        for (String base : CPU_DIRS) {
            File dir = new File(base);
            File[] list = dir.listFiles();
            if (list == null) {
                continue;
            }
            for (File f : list) {
                if (!f.getName().startsWith("policy")) {
                    continue;
                }
                Long v = readLong(new File(f, "cpuinfo_max_freq"));
                if (v != null && v > max) {
                    max = v;
                }
            }
        }
        if (max <= 0) {
            return null;
        }
        return String.format(Locale.US, "%.1f", max / 1000000.0);
    }

    private static Integer cpuCoreCount() {
        File dir = new File("/sys/devices/system/cpu");
        File[] list = dir.listFiles();
        if (list == null) {
            return null;
        }
        int n = 0;
        for (File f : list) {
            if (f.getName().matches("cpu[0-9]+")) {
                n++;
            }
        }
        return n > 0 ? Integer.valueOf(n) : null;
    }

    /** ro.soc.model 映射成 vivo 的说法 */
    private static String socModelName() {
        String soc = getProp("ro.soc.model");
        if (soc == null) {
            soc = "";
        }
        soc = soc.toUpperCase(Locale.US);
        if (soc.startsWith("SM8650")) {
            // 目标平台为六核（1+4+1）的裁剪版旗舰 SoC
            return "第三代骁龙8";
        }
        if (soc.startsWith("SM8635")) {
            return "第三代骁龙8s";
        }
        if (soc.startsWith("SM8550")) {
            return "第二代骁龙8";
        }
        if (soc.startsWith("SM8475")) {
            return "第一代骁龙8+";
        }
        if (soc.startsWith("SM8450")) {
            return "第一代骁龙8";
        }
        if (soc.startsWith("SM7675")) {
            return "第三代骁龙7+";
        }
        if (soc.startsWith("SM7550")) {
            return "第三代骁龙7";
        }
        if (soc.startsWith("SM")) {
            return "骁龙 " + soc;
        }
        return soc.isEmpty() ? "骁龙" : soc;
    }

    private static String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class).invoke(null, key);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Long readLong(File f) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String s = br.readLine();
            if (s == null) {
                return null;
            }
            return Long.valueOf(Long.parseLong(s.trim()));
        } catch (Throwable t) {
            return null;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static Map<String, String> readCfg() {
        Map<String, String> m = new HashMap<String, String>();
        for (String p : CFG_PATHS) {
            File f = new File(p);
            if (!f.exists()) {
                continue;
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
                log("cfg loaded from " + p + " keys=" + m.keySet());
                return m;
            } catch (Throwable t) {
                log("cfg read failed " + p + ": " + t);
            } finally {
                if (br != null) {
                    try {
                        br.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return m;
    }

    private static void log(String s) {
        XposedBridge.log(TAG + ": " + s);
        try {
            android.util.Log.i(TAG, s);
        } catch (Throwable ignored) {
        }
    }
}
