package com.tb710.forceland;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 强制指定 App 在 OriginOS Pad 上以「整屏横屏」运行（并入 com.tb710.fixall 版）。
 *
 * 来源：交接包 com.tb710.forceland/out5.apk 的 Hook.java（2026-11-15 实机验证酷安/B站/抖音有效），
 * 本文件只做三件事：①包名白名单改为可配置且默认含 com.dragon.read（番茄免费小说）；
 * ②所有开关走 cfg 文件，改完不需要重装 APK；③探针写文件加体积上限。
 *
 * 两步策略（缺一不可，见 分析_横屏适配.md）：
 *  1) 把目标包移出 vivo multi-landscape 容器，退回标准 fullscreen：
 *     com.android.server.wm.VivoMultiLandsWindowService#isPackageEnableMultiLands(String) -> false
 *     com.android.server.wm.VivoMultiLandsWindowService#isPackageEnableMultiLandsNotPadLand(String) -> false
 *     com.android.server.multilandswin.config.VivoMultiLandsConfigManager#isPackageEnable(String) -> false
 *  2) 把 ActivityRecord 的方向查询改成横屏，避免 App 自己声明 portrait 后被转成整屏竖屏/letterbox：
 *     getRequestedConfigurationOrientation(boolean) -> 2  (Configuration.ORIENTATION_LANDSCAPE)
 *     getOrientation(int, boolean, boolean)      -> 0  (ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
 *     getRequestedOrientation()                  -> 0
 *  可选 3)（默认关，flandpfd=1 才开）vivo 的「给 Pad 强制竖屏」实现体：
 *     com.android.server.wm.VivoActivityRecordImpl#appOrientationForcePortForPad() -> false
 *
 * cfg（两处任一存在即读，改完即时生效、无需重装；读不到就用默认值）：
 *   /data/system/tb710_fland.cfg
 *   /data/local/tmp/lafix.cfg        （与 lafix 同一个文件，追加 fland* 行即可）
 *   fland=1        总开关（0=完全不挂钩）
 *   flandall=1     对所有"用户 App"生效（系统应用永远不动）；0=只处理白名单
 *   flandgames=1   跳过自己声明为原生横屏的 Activity（游戏类，多为 LANDSCAPE/SENSOR_LANDSCAPE）
 *   flandskip=...  排除名单（逗号分隔，优先级最高）
 *   flandpkgs=...  追加白名单（逗号分隔）
 *   flandonly=...  覆盖白名单（逗号分隔，默认名单作废）
 *   flandorient=13 强制值：13=FULL_USER(跟随握持+认正反，默认) 6=SENSOR_LANDSCAPE 10=FULL_SENSOR
 *                  11=USER_LANDSCAPE 2=USER 0=LANDSCAPE(旧硬编码，不认正反，别用)
 *   flandcfg=0      getRequestedConfigurationOrientation 的返回：0=UNDEFINED(默认) 2=LANDSCAPE
 *   flandml=1      是否启用第 1 步（多窗容器开关）
 *   flandmw=0      第 1 步的方向：0=踢出多窗容器（普通全屏跟随，默认）；1=强制进多窗容器（绕过白名单）
 *   flandpfd=0     是否启用第 3 步（vivo 强制竖屏实现体）
 *   flandbeacon=1  是否写 /data/system/forceland_probe.txt 探针
 */
public final class Hook implements IXposedHookLoadPackage {

    private static final String TAG = "[ForceLand] ";
    private static final String BEACON = "/data/system/forceland_probe.txt";
    private static final long BEACON_MAX = 262144L;
    private static final String CFG_MAIN = "/data/system/tb710_fland.cfg";
    private static final String CFG_LAFIX = "/data/local/tmp/lafix.cfg";

    private static final String RECORD = "com.android.server.wm.ActivityRecord";
    private static final String VIVO_RECORD_IMPL = "com.android.server.wm.VivoActivityRecordImpl";
    private static final String CONFIG_MGR =
            "com.android.server.multilandswin.config.VivoMultiLandsConfigManager";
    private static final String ML_SERVICE =
            "com.android.server.wm.VivoMultiLandsWindowService";

    /** Configuration.ORIENTATION_LANDSCAPE */
    private static final int CONFIG_LANDSCAPE = 2;
    /** Configuration.ORIENTATION_UNDEFINED（交给系统按当前显示方向决定） */
    private static final int CONFIG_UNDEFINED = 0;
    /** ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE（= 固定在自然方向的那个横屏，不认正反，2026-11-16 已证不可用） */
    private static final int SCREEN_LANDSCAPE = 0;
    /** ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR：四个方向都跟随握持 */
    private static final int SCREEN_FULL_SENSOR = 10;
    /** ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE：只横屏，但认正反 */
    private static final int SCREEN_SENSOR_LANDSCAPE = 6;
    /** ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE：跟随系统旋转开关的横屏 */
    private static final int SCREEN_USER_LANDSCAPE = 11;
    /** ActivityInfo.SCREEN_ORIENTATION_USER：完全跟随系统旋转设置/握持方向 */
    private static final int SCREEN_USER = 2;
    /** ActivityInfo.SCREEN_ORIENTATION_FULL_USER：跟随握持 + 认正反 + 尊重旋转锁定 */
    private static final int SCREEN_FULL_USER = 13;

    /** 默认白名单：交接包验证过的 3 个 + 番茄免费小说 + 系统「指南针」。 */
    private static final Set<String> DEFAULT_TARGETS = new HashSet<>(Arrays.asList(
            "com.coolapk.market",
            "tv.danmaku.bili",
            "com.ss.android.ugc.aweme",
            "com.dragon.read",
            // 2026-11-19（机主要求）：系统「指南针」10 个 Activity 全部写死
            // android:screenOrientation="portrait"(1) ⇒ Pad 上只能正向竖屏。
            // 列进白名单后按 flandorient 走，默认 13(FULL_USER) = 四个方向跟随握持
            // （尊重系统「自动旋转」开关；要强行四向不看开关可改 flandorient=10）。
            // ⚠️ 本模块的 shouldForce() 对显式白名单不做"系统应用"过滤，所以系统 App 也生效。
            // 不想要了：cfg 里写 flandskip=com.vivo.compass 即可。
            "com.vivo.compass"
    ));

    /** ApplicationInfo.FLAG_SYSTEM / FLAG_UPDATED_SYSTEM_APP：有任意一个就算系统应用，不动它。 */
    private static final int FLAG_SYSTEM = 0x1;
    private static final int FLAG_UPDATED_SYSTEM_APP = 0x80;

    /** ActivityInfo.screenOrientation 里属于"原生横屏"的取值：这些 App（多为游戏）放行不动。 */
    private static final Set<Integer> NATIVE_LANDSCAPE = new HashSet<>(Arrays.asList(
            0,   // SCREEN_ORIENTATION_LANDSCAPE
            6,   // SENSOR_LANDSCAPE
            8,   // REVERSE_LANDSCAPE
            11   // USER_LANDSCAPE
    ));

    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    private static final java.util.Map<String, Boolean> USER_APP = new ConcurrentHashMap<>();
    private static final java.util.Map<String, String> DECIDED = new ConcurrentHashMap<>();

    private static volatile Set<String> targets = DEFAULT_TARGETS;
    private static volatile Set<String> skipPkgs = new HashSet<>();
    private static volatile boolean allUserApps = true;      // flandall，默认对全部用户 App 生效
    private static volatile boolean skipLandscape = true;    // flandgames，默认跳过原生横屏
    private static volatile boolean beaconEnabled = true;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp == null) {
                return;
            }
            if (!"android".equals(lp.processName) && !"android".equals(lp.packageName)) {
                return;
            }
            java.util.Map<String, String> cfg = cfg();
            reloadTargets(cfg);
            beaconEnabled = !"0".equals(cfg.get("flandbeacon"));
            allUserApps = !"0".equals(cfg.get("flandall"));
            skipLandscape = !"0".equals(cfg.get("flandgames"));
            if ("0".equals(cfg.get("fland"))) {
                beacon("forceland disabled by cfg fland=0");
                return;
            }
            beacon("enter system_server, targets=" + targets + " skip=" + skipPkgs
                    + " allUserApps=" + allUserApps + " skipLandscape=" + skipLandscape);

            if (!"0".equals(cfg.get("flandml"))) {
                // flandmw=1 ⇒ 让目标 App "进"多窗容器（等于绕过 vivo 白名单）；
                // 默认 flandmw=0 ⇒ 把目标 App 踢出容器，退回普通全屏（forceland 原本的行为）
                boolean inContainer = "1".equals(cfg.get("flandmw"));
                hookPkgBool(lp, ML_SERVICE, "isPackageEnableMultiLands", inContainer);
                hookPkgBool(lp, ML_SERVICE, "isPackageEnableMultiLandsNotPadLand", inContainer);
                hookPkgBool(lp, CONFIG_MGR, "isPackageEnable", inContainer);
                beacon("step1 mode: " + (inContainer ? "force-TRUE (进多窗容器)" : "force-false (踢出容器/全屏)"));
            } else {
                beacon("step1 (multi-lands exclusion) skipped by cfg flandml=0");
            }

            if ("1".equals(cfg.get("flandmw"))) {
                // 进多窗容器时不要再改 Activity 方向，交给 vivo 容器自己排版
                beacon("orientation hooks skipped (flandmw=1)");
                beacon("hooks attempted");
                return;
            }

            // 2026-11-16 修正：原来硬编码 SCREEN_ORIENTATION_LANDSCAPE(0)，它不认正反、也不认握持方向，
            // 实测「反向竖屏下打开番茄 → 必定被摆成正向竖屏/正向横屏，反向永远进不去」。
            // 现在改成 cfg 可调，默认 FULL_SENSOR(10) = 全屏跟随握持的四个方向。
            int forcedOrientation = intCfg(cfg.get("flandorient"), SCREEN_FULL_USER, new int[]{
                    SCREEN_LANDSCAPE, SCREEN_FULL_SENSOR, SCREEN_SENSOR_LANDSCAPE,
                    SCREEN_USER_LANDSCAPE, SCREEN_USER, SCREEN_FULL_USER});
            int forcedConfigOrientation = intCfg(cfg.get("flandcfg"), CONFIG_UNDEFINED, new int[]{
                    CONFIG_UNDEFINED, CONFIG_LANDSCAPE});
            beacon("orientation: flandorient=" + forcedOrientation
                    + " flandcfg=" + forcedConfigOrientation
                    + " (0=LANDSCAPE 6=SENSOR_LANDSCAPE 10=FULL_SENSOR 11=USER_LANDSCAPE 2=USER)");

            hookOrientation(lp, "getRequestedConfigurationOrientation", forcedConfigOrientation,
                    boolean.class);
            hookOrientation(lp, "getOrientation", forcedOrientation,
                    int.class, boolean.class, boolean.class);
            hookOrientation(lp, "getRequestedOrientation", forcedOrientation);

            if ("1".equals(cfg.get("flandpfd"))) {
                hookVivoForcePort(lp);
            }
            beacon("hooks attempted");
        } catch (Throwable t) {
            log("handleLoadPackage failed: " + t);
        }
    }

    // ---------------------------------------------------------------- 目标名单

    private static void reloadTargets(java.util.Map<String, String> cfg) {
        String only = cfg.get("flandonly");
        String extra = cfg.get("flandpkgs");
        Set<String> out = new LinkedHashSet<>();
        if (only != null) {
            addAll(out, only);
        } else {
            out.addAll(DEFAULT_TARGETS);
        }
        if (extra != null) {
            addAll(out, extra);
        }
        targets = out;

        Set<String> skip = new HashSet<>();
        String skipCsv = cfg.get("flandskip");
        if (skipCsv != null) {
            addAll(skip, skipCsv);
        }
        skipPkgs = skip;
    }

    private static void addAll(Set<String> out, String csv) {
        for (String part : csv.split(",")) {
            String s = part.trim();
            if (s.length() > 1) {
                out.add(s);
            }
        }
    }

    private static boolean isTarget(Object name) {
        return name instanceof String && targets.contains(name);
    }

    /**
     * 是否要处理这个包：显式白名单优先；否则 flandall=1 时对所有"用户 App"生效。
     * 系统应用（FLAG_SYSTEM / FLAG_UPDATED_SYSTEM_APP）一律不碰。
     */
    private static boolean shouldForce(Object name) {
        if (!(name instanceof String)) {
            return false;
        }
        String pkg = (String) name;
        if (skipPkgs.contains(pkg)) {
            return false;
        }
        if (targets.contains(pkg)) {
            return true;
        }
        return allUserApps && isUserApp(pkg);
    }

    private static boolean isUserApp(String pkg) {
        Boolean cached = USER_APP.get(pkg);
        if (cached != null) {
            return cached.booleanValue();
        }
        boolean user = false;
        // android.app.AppGlobals / IPackageManager 是隐藏 API，编译期不能直接引用 ⇒ 反射调用
        try {
            Class<?> globals = Class.forName("android.app.AppGlobals");
            Object pm = globals.getMethod("getPackageManager").invoke(null);
            Object ai = pm.getClass()
                    .getMethod("getApplicationInfo", String.class, long.class, int.class)
                    .invoke(pm, pkg, Long.valueOf(0L), Integer.valueOf(0));
            if (ai != null) {
                int flags = ai.getClass().getField("flags").getInt(ai);
                user = (flags & (FLAG_SYSTEM | FLAG_UPDATED_SYSTEM_APP)) == 0;
            }
        } catch (Throwable ignored) {
        }
        USER_APP.put(pkg, Boolean.valueOf(user));
        return user;
    }

    /** 这个 Activity 自己声明的是不是"原生横屏"（游戏类）——是的话放行，别去改它。 */
    private static boolean declaredLandscape(Object record) {
        try {
            Object info = XposedHelpers.getObjectField(record, "info");
            if (info == null) {
                return false;
            }
            int so = XposedHelpers.getIntField(info, "screenOrientation");
            return NATIVE_LANDSCAPE.contains(Integer.valueOf(so));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void decideOnce(String pkg, String what) {
        String key = pkg + "|" + what;
        if (DECIDED.put(key, what) == null) {
            beacon("decision " + pkg + " -> " + what);
        }
    }

    /** 解析 cfg 里的整数；不在白名单里就用默认值（防止写错值把方向搞乱）。 */
    private static int intCfg(String raw, int def, int[] allowed) {
        if (raw == null) {
            return def;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            for (int a : allowed) {
                if (a == v) {
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ---------------------------------------------------------------- 第 1 步

    private static void hookPkgBool(XC_LoadPackage.LoadPackageParam lp,
                                    String className, final String methodName,
                                    final boolean forced) {
        try {
            XposedHelpers.findAndHookMethod(className, lp.classLoader, methodName,
                    String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object arg = param.args[0];
                                if (shouldForce(arg)) {
                                    Object orig = param.getResult();
                                    param.setResult(forced);
                                    beaconOnce(methodName + ":" + arg + " orig=" + orig
                                            + " -> " + forced);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            beacon("hooked " + className + "#" + methodName);
        } catch (Throwable failure) {
            beacon("hook " + methodName + " failed: " + failure);
        }
    }

    // ---------------------------------------------------------------- 第 2 步

    private static void hookOrientation(XC_LoadPackage.LoadPackageParam lp, String method,
                                        final int forced, Class<?>... parameters) {
        try {
            XposedHelpers.findAndHookMethod(RECORD, lp.classLoader, method, append(parameters,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object name = XposedHelpers.getObjectField(
                                        param.thisObject, "packageName");
                                if (!shouldForce(name)) {
                                    return;
                                }
                                String pkg = (String) name;
                                if (skipLandscape && declaredLandscape(param.thisObject)) {
                                    decideOnce(pkg, "skip-native-landscape");
                                    return;
                                }
                                decideOnce(pkg, method + " -> " + forced);
                                param.setResult(forced);
                            } catch (Throwable ignored) {
                            }
                        }
                    }));
            beacon("hooked " + method);
        } catch (Throwable failure) {
            beacon("hook " + method + " failed: " + failure);
        }
    }

    // ---------------------------------------------------------------- 第 3 步（可选）

    private static void hookVivoForcePort(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod(VIVO_RECORD_IMPL, lp.classLoader,
                    "appOrientationForcePortForPad", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                // VivoActivityRecordImpl.mActivityRecord : ActivityRecord
                                Object record = XposedHelpers.getObjectField(
                                        param.thisObject, "mActivityRecord");
                                if (record == null) {
                                    return;
                                }
                                Object pkg = XposedHelpers.getObjectField(record, "packageName");
                                if (shouldForce(pkg)) {
                                    param.setResult(Boolean.FALSE);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            beacon("hooked " + VIVO_RECORD_IMPL + "#appOrientationForcePortForPad");
        } catch (Throwable failure) {
            beacon("hook appOrientationForcePortForPad failed: " + failure);
        }
    }

    // ---------------------------------------------------------------- cfg

    private static java.util.Map<String, String> cfg() {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        try {
            File main = new File(CFG_MAIN);
            File lafix = new File(CFG_LAFIX);
            File use = main.exists() ? main : lafix;
            if (!use.exists()) {
                return out;
            }
            for (String line : readLines(use)) {
                String s = line.trim();
                if (s.length() == 0 || s.charAt(0) == '#') {
                    continue;
                }
                int eq = s.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                out.put(s.substring(0, eq).trim(), s.substring(eq + 1).trim());
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String[] readLines(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) {
                buf.write(tmp, 0, n);
            }
            in.close();
            return new String(buf.toByteArray(), "UTF-8").split("\n");
        } catch (Throwable t) {
            return new String[0];
        }
    }

    // ---------------------------------------------------------------- 杂项

    private static Object[] append(Class<?>[] types, Object tail) {
        Object[] all = new Object[types.length + 1];
        System.arraycopy(types, 0, all, 0, types.length);
        all[types.length] = tail;
        return all;
    }

    private static void beaconOnce(String message) {
        if (SEEN.add(message)) {
            beacon(message);
        }
    }

    private static void beacon(String message) {
        try {
            if (beaconEnabled) {
                File f = new File(BEACON);
                if (f.length() > BEACON_MAX) {
                    f.delete();
                }
                FileOutputStream out = new FileOutputStream(BEACON, true);
                out.write((System.currentTimeMillis() + " " + message + "\n").getBytes("UTF-8"));
                out.close();
            }
        } catch (Throwable ignored) {
        }
        log(message);
    }

    private static void log(String message) {
        try {
            XposedBridge.log(TAG + message);
        } catch (Throwable ignored) {
        }
    }
}
