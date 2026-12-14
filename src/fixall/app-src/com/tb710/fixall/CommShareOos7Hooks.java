package com.tb710.fixall;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * OriginOS 7「原生通信共享」LSPosed 侧必选项移植（2026-11-24，对照 OOS7 v2.2 文档 §4）。
 *
 * 本类只补我们原本缺的那几段，已有的不重复实现（避免互相打架）：
 *   已有  com.tb710.fixall.ChannelForce        -> com.vivo.connect.ConnectOptions$Builder.build() 改 channel=4
 *   已有  com.tb710.softcipher.Hook            -> WifiP2pServerImpl.O0()（混淆版名）GO 信道修正
 *   已有  com.launcheranim.probe.LauncherAnimProbe
 *         -> com.vivo.ic.SystemUtils.getUfsid/getEmmcId 兜底（com.bbk.account / com.bbk.cloud）
 *         -> com.vivo.handoff.core.c5.j 主线程预初始化
 *
 * 本类新增（OOS7 §4.1「必选」）：
 *   1) com.vivo.connbase : CoworkCaller 主线程预初始化 + Looper.myLooper() 兜底
 *                          （worker 线程首次触碰 CoworkCaller -> ExceptionInInitializerError）
 *   2) com.vivo.connbase : 非混淆类名 com.vivo.connbase.connect.ConnectOptions$Builder 改 channel=4
 *   3) com.vivo.connbase : VivoConnectService$Client.connect(Messenger,...,json,...) 的
 *                          json 里 "connect_channel" 改 4（新 API 走 JSON，builder 那条路不经过）
 *   4) com.vivo.vdfs     : com.vivo.connect.ConnectOptions$Builder 改 channel=4
 *   5) com.vivo.connbase : WifiP2pServerImpl.selectBestChannel（未混淆名）5GHz GO 信道合规修正
 *   6) android           : com.vivo.services.common.VivoCommonService 的 ufsId 兜底
 *                          （无 /sys/ufs/ufsid 时设备绑定列表 HTTP 400）
 *   7) com.bbk.account / com.vivo.space / com.android.settings / com.bbk.cloud :
 *                          com.vivo.ic.SystemUtils.getUfsid/getEmmcId 兜底（与 6 同一份 ID）
 *
 * cfg（两处任一存在即读；改完不用重装，重启对应进程即可）：
 *   /data/system/tb710_commshare.cfg
 *   /data/local/tmp/lafix.cfg
 *   cschan=1        connect_channel -> 4（+ SERVICE_WLAN 时 data_amount=1）
 *   cscowork=1      CoworkCaller 预初始化 + Looper 兜底
 *   csgo=1          selectBestChannel 5GHz GO 信道修正
 *   csufsid=1       VivoCommonService / SystemUtils 的 ufsId 兜底
 *   csufsidforce=1  框架侧也强制返回同一份合成 ID（默认 1：与 LauncherAnimProbe 的
 *                   SystemUtils 替换值保持一致，否则两边不一致反而更容易 400）
 *   cscloud=0       bbk.cloud / vivo.gallery 仅 Wi-Fi 自动同步（防偷跑手机流量，默认关）
 *   csverbose=1     每次都打 connect/build 明细日志（默认 1）
 *   cschanforce=1   2026-11-24：所有 connect* 重载 + ConnectOptions$Builder 的
 *                   setConnectChannel/build() 前一律强制 connect_channel=4（默认 1）
 *   csufsidfile     ufsId 主落盘路径（默认 /data/adb/tb710_ufsid，0600）；
 *                   另镜像 /data/local/tmp/tb710_ufsid 供 app 进程读同一份
 *   csufsidlog=1    ufsId 读取/生成/落盘明细日志（默认 1）
 *
 * 全部日志 tag 都是 CSHook，logcat -s CSHook 即可看到。
 */
public final class CommShareOos7Hooks implements IXposedHookLoadPackage {

    private static final String TAG = "CSHook: ";
    private static final String LOG_TAG = "CSHook";
    private static final String CFG_MAIN = "/data/system/tb710_commshare.cfg";
    private static final String CFG_LAFIX = "/data/local/tmp/lafix.cfg";

    /**
     * ufsId 持久化（2026-11-24）：首次生成后落盘，之后所有进程 / 重启读同一值。
     * 主路径按需求写 /data/adb/tb710_ufsid（0600）；但 app 进程（uid 10000+）
     * 无法在 0700 的 /data/adb 下读写，所以再镜像一份到 /data/local/tmp
     * （父目录 0771 shell:shell，o+x 可穿过、文件 0644 可读），保证「所有进程
     * 读到同一个值」这件事真的成立。可用 cfg `csufsidfile` 改主路径。
     */
    private static final String UFSID_PRIMARY = "/data/adb/tb710_ufsid";
    private static final String UFSID_MIRROR = "/data/local/tmp/tb710_ufsid";

    private static final String PKG_CONNBASE = "com.vivo.connbase";
    private static final String PKG_VDFS = "com.vivo.vdfs";
    /** 与服务端/对端协商用的 service id（与 ChannelForce 保持一致）。 */
    private static final int FORCE_CHANNEL = 4;

    private static final String CLS_BUILDER_CN = "com.vivo.connbase.connect.ConnectOptions$Builder";
    private static final String CLS_BUILDER_LG = "com.vivo.connect.ConnectOptions$Builder";
    private static final String CLS_CLIENT = "com.vivo.connbase.VivoConnectService$Client";
    private static final String CLS_COWORK = "com.vivo.connbase.connectcenter.bussiness.CoworkCaller";
    private static final String CLS_P2P = "com.vivo.connbase.wifi.p2p.WifiP2pServerImpl";
    private static final String CLS_VCS = "com.vivo.services.common.VivoCommonService";
    private static final String CLS_SYSUTILS = "com.vivo.ic.SystemUtils";

    private static volatile String fallbackUfsId;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp == null || lp.packageName == null) return;
            final String pkg = lp.packageName;
            final ClassLoader cl = lp.classLoader;

            if (PKG_CONNBASE.equals(pkg)) {
                Map<String, String> cfg = cfg();
                if (on(cfg, "cscowork")) hookCoworkCaller(cl);
                final boolean force = on(cfg, "cschanforce");
                if (on(cfg, "cschan") || force) {
                    hookConnectBuilder(cl, CLS_BUILDER_CN, cfg, force);
                    hookConnectBuilder(cl, CLS_BUILDER_LG, cfg, force);
                    hookClientConnect(cl, CLS_CLIENT, cfg, force);
                }
                if (force) hookAllConnectOverloads(cl, CLS_CLIENT, "connbase");
                if (on(cfg, "csgo")) hookSelectBestChannel(cl);
                if (on(cfg, "csufsid")) hookSystemUtilsUfsid(cl);
                return;
            }
            if (PKG_VDFS.equals(pkg)) {
                Map<String, String> cfg = cfg();
                final boolean force = on(cfg, "cschanforce");
                if (on(cfg, "cschan") || force) {
                    hookConnectBuilder(cl, CLS_BUILDER_LG, cfg, force);
                    hookConnectBuilder(cl, CLS_BUILDER_CN, cfg, force);
                    hookClientConnect(cl, "com.vivo.connect.VivoConnectService$Client", cfg, force);
                }
                if (force) hookAllConnectOverloads(cl, "com.vivo.connect.VivoConnectService$Client", "vdfs");
                return;
            }
            if ("android".equals(pkg) || "system".equals(pkg)) {
                Map<String, String> cfg = cfg();
                if (on(cfg, "csufsid")) hookVivoCommonService(cl, cfg);
                return;
            }
            if ("com.bbk.account".equals(pkg) || "com.bbk.cloud".equals(pkg)
                    || "com.vivo.space".equals(pkg) || "com.android.settings".equals(pkg)) {
                Map<String, String> cfg = cfg();
                if (on(cfg, "csufsid")) hookSystemUtilsUfsid(cl);
                if ("com.bbk.cloud".equals(pkg) && on(cfg, "cscloud")) hookCloudWifiOnlySync(cl);
                return;
            }
            if ("com.vivo.gallery".equals(pkg)) {
                Map<String, String> cfg = cfg();
                if (on(cfg, "cscloud")) hookGalleryMobileSync(cl);
            }
        } catch (Throwable t) {
            log("handleLoadPackage(" + (lp == null ? "null" : lp.packageName) + ") err: " + t);
        }
    }

    // ------------------------------------------------------------------ 1) CoworkCaller

    /**
     * CoworkCaller.<clinit> 会用 Looper.myLooper() 造 Handler；本机首个调用方是
     * ScheduledThreadPool worker，无 Looper -> NPE -> ExceptionInInitializerError，
     * 之后整个进程里 cowork 通知通道全废。两步兜底：
     *   a) 主线程先 Class.forName 触发一次初始化；
     *   b) 万一还是从 worker 线程进来，myLooper() 为 null 且栈里有 CoworkCaller 就回主 Looper。
     */
    private static void hookCoworkCaller(ClassLoader cl) {
        if (Looper.myLooper() != null) {
            try {
                Class.forName(CLS_COWORK, true, cl);
                log("CoworkCaller pre-initialized on main thread");
            } catch (Throwable t) {
                log("CoworkCaller pre-init err: " + t);
            }
        }
        try {
            XposedHelpers.findAndHookMethod("android.os.Looper", cl, "myLooper", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (p.getResult() != null) return;
                    try {
                        for (StackTraceElement el : new Throwable().getStackTrace()) {
                            String cn = el.getClassName();
                            if (cn != null && cn.contains("CoworkCaller")) {
                                p.setResult(Looper.getMainLooper());
                                log("supplied mainLooper for CoworkCaller.<clinit>");
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("Looper.myLooper fallback installed");
        } catch (Throwable t) {
            log("hook Looper.myLooper err: " + t);
        }
        // App.onCreate 之后再补一次（进程早期 ClassLoader 可能还没准备好）
        try {
            Class<?> app = XposedHelpers.findClassIfExists("com.vivo.connbase.App", cl);
            if (app != null) {
                XposedHelpers.findAndHookMethod(app, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        try {
                            Class.forName(CLS_COWORK, true, cl);
                            log("CoworkCaller pre-init (App.onCreate) ok");
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------ 2/4) builder -> channel 4

    private static void hookConnectBuilder(ClassLoader cl, String clsName, Map<String, String> cfg,
                                           boolean force) {
        Class<?> b = XposedHelpers.findClassIfExists(clsName, cl);
        if (b == null) {
            log("builder not found: " + clsName);
            return;
        }
        // 4) cschanforce: 连 setter 一起钉死，保证 build() 拿到的 builder 状态就是 4
        if (force) {
            for (String setter : new String[]{"setConnectChannel", "connectChannel"}) {
                try {
                    XposedBridge.hookAllMethods(b, setter, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args == null || p.args.length == 0) return;
                                if (num(p.args[0], -1) == FORCE_CHANNEL) return;
                                log("cschanforce setter " + p.method.getName() + " "
                                        + num(p.args[0], -1) + "->" + FORCE_CHANNEL);
                                p.args[0] = FORCE_CHANNEL;
                            } catch (Throwable t) {
                                log("cschanforce setter err: " + t);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            XposedBridge.hookAllMethods(b, "build", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object opts = p.getResult();
                        if (opts == null) return;
                        String service = str(invoke0(opts, "getServiceId", "serviceId"));
                        int channel = num(invoke0(opts, "getConnectChannel", "connectChannel"), -1);
                        int amount = num(invoke0(opts, "getDataAmount", "dataAmount"), Integer.MIN_VALUE);
                        int mode = num(invoke0(opts, "getTransferMode", "transferMode"), -1);
                        if (!force && !shouldRewrite(service, channel, amount, mode)) return;
                        setChannel(opts, FORCE_CHANNEL);
                        if (channel == 1) setDataAmount(opts, 1);
                        log("cschan builder " + service + " channel " + channel + "->" + FORCE_CHANNEL
                                + (force ? " (forced)" : "")
                                + (channel == 1 ? " data_amount->1" : ""));
                    } catch (Throwable t) {
                        log("builder hook body err: " + t);
                    }
                }
            });
            log("builder hooked: " + clsName + " force=" + force);
        } catch (Throwable t) {
            log("hook builder " + clsName + " err: " + t);
        }
    }

    private static Object invoke0(Object obj, String method, String field) {
        try {
            return XposedHelpers.callMethod(obj, method);
        } catch (Throwable ignored) {
        }
        try {
            return XposedHelpers.getObjectField(obj, field);
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void setChannel(Object opts, int v) {
        try {
            XposedHelpers.callMethod(opts, "setConnectChannel", v);
        } catch (Throwable ignored) {
            try {
                XposedHelpers.setIntField(opts, "connectChannel", v);
            } catch (Throwable ignored2) {
            }
        }
    }

    private static void setDataAmount(Object opts, int v) {
        try {
            XposedHelpers.callMethod(opts, "setDataAmount", v);
        } catch (Throwable ignored) {
            try {
                XposedHelpers.setIntField(opts, "dataAmount", v);
            } catch (Throwable ignored2) {
            }
        }
    }

    // ------------------------------------------------------------------ 3) Client.connect JSON

    /**
     * 新 API：VivoConnectService$Client.connect(Messenger, String devName, String devId,
     * String jsonOptions, IConnectionCallback)。json 里带 connect_channel。方法名/参数表各版本
     * 可能不同，所以 hookAllMethods 后按内容挑「含 connect_channel 的 String 参数」。
     */
    private static void hookClientConnect(ClassLoader cl, String clsName, Map<String, String> cfg,
                                          boolean force) {
        Class<?> c = XposedHelpers.findClassIfExists(clsName, cl);
        if (c == null) {
            log("client not found: " + clsName);
            return;
        }
        try {
            XposedBridge.hookAllMethods(c, "connect", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null) return;
                        for (int i = 0; i < p.args.length; i++) {
                            Object a = p.args[i];
                            if (!(a instanceof String)) continue;
                            String s = (String) a;
                            if (s.indexOf("connect_channel") < 0) continue;
                            JSONObject o = new JSONObject(s);
                            String service = o.optString("service_id", "");
                            int channel = o.optInt("connect_channel", -1);
                            int amount = o.optInt("data_amount", Integer.MIN_VALUE);
                            int mode = o.optInt("transfer_mode", -1);
                            if (!force && !shouldRewrite(service, channel, amount, mode)) return;
                            o.put("connect_channel", FORCE_CHANNEL);
                            if (channel == 1) o.put("data_amount", 1);
                            p.args[i] = o.toString();
                            log("cschan client " + service + " channel " + channel + "->" + FORCE_CHANNEL
                                    + (force ? " (forced)" : ""));
                            return;
                        }
                    } catch (Throwable t) {
                        log("client hook body err: " + t);
                    }
                }
            });
            log("client.connect hooked: " + clsName + " force=" + force);
        } catch (Throwable t) {
            log("hook client " + clsName + " err: " + t);
        }
    }

    /**
     * 4) cschanforce：把目标类里**所有** connect* 重载都挂上，保证每条通道协商
     *    路径（Messenger / JSON 字符串 / 变参）都强制 connect_channel=4。
     *    - JSON 里已有 connect_channel：改成 4
     *    - JSON 里没有这个键：补上 4（只对对象型 JSON 生效）
     *    - 非 JSON 字符串 / 其它参数：不碰
     */
    private static void hookAllConnectOverloads(ClassLoader cl, String clsName, String where) {
        Class<?> c = XposedHelpers.findClassIfExists(clsName, cl);
        if (c == null) {
            log("cschanforce: connect* class not found: " + clsName);
            return;
        }
        int n = 0;
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (!m.getName().startsWith("connect")) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args == null) return;
                                for (int i = 0; i < p.args.length; i++) {
                                    Object a = p.args[i];
                                    if (!(a instanceof String)) continue;
                                    String s = (String) a;
                                    int at = s.indexOf('{');
                                    if (at < 0 || at > 2) continue;
                                    JSONObject o = new JSONObject(s.substring(at));
                                    if (o.has("connect_channel")) {
                                        int old = o.optInt("connect_channel", -1);
                                        if (old == FORCE_CHANNEL) continue;
                                        o.put("connect_channel", FORCE_CHANNEL);
                                        p.args[i] = o.toString();
                                        log("cschan " + where + " " + p.method.getName()
                                                + " connect_channel " + old + "->" + FORCE_CHANNEL);
                                    } else {
                                        o.put("connect_channel", FORCE_CHANNEL);
                                        p.args[i] = o.toString();
                                        log("cschan " + where + " " + p.method.getName()
                                                + " connect_channel injected " + FORCE_CHANNEL);
                                    }
                                }
                            } catch (Throwable t) {
                                log("cschan " + where + " hook body err: " + t);
                            }
                        }
                    });
                    n++;
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log("cschanforce enumerate " + clsName + " err: " + t);
        }
        log("cschanforce " + where + ": hooked " + n + " connect* overload(s) on " + clsName);
    }

    /** OOS7 §4.2A 命中规则：只有这 4 个 service 的这两种组合才改，其余一律不动。 */
    private static boolean shouldRewrite(String service, int channel, int amount, int mode) {
        if (service == null) return false;
        if ("com.vivo.handoff.SERVICE".equals(service) && channel == 0 && amount == 0) return true;
        if ("com.vivo.handoff.SERVICE_WLAN".equals(service) && channel == 1 && amount == -1) return true;
        if (channel == 0 && mode == 1) {
            if ("com.vivo.vdfs.device.connect.BR".equals(service) && amount == 0) return true;
            if ("com.vivo.vdfs.device.connect.P2P".equals(service) && amount == 1) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ 5) P2P GO channel

    private static void hookSelectBestChannel(ClassLoader cl) {
        Class<?> p2p = XposedHelpers.findClassIfExists(CLS_P2P, cl);
        if (p2p == null) {
            log("WifiP2pServerImpl not found");
            return;
        }
        XC_MethodHook hook = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (p.hasThrowable()) return;
                try {
                    Object res = p.getResult();
                    if (!(res instanceof Integer)) return;
                    int selected = (Integer) res;
                    if (selected < 36 || selected > 177) return;   // 2.4G 不动
                    int local = 0;
                    try {
                        local = num(invoke0(p.thisObject, "getCurrentWifiFrequency", "y"), 0);
                    } catch (Throwable ignored) {
                    }
                    int remote = (p.args != null && p.args.length > 1 && p.args[1] instanceof Integer)
                            ? (Integer) p.args[1] : 0;
                    int[] allowed = null;
                    int[] usable = null;
                    try {
                        Class<?> app = XposedHelpers.findClassIfExists("com.vivo.connbase.App", cl);
                        Context ctx = app == null ? null : (Context) XposedHelpers.callStaticMethod(app, "getInstance");
                        if (ctx != null) {
                            android.net.wifi.WifiManager wifi =
                                    (android.net.wifi.WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                            if (wifi != null) {
                                int opGo = android.net.wifi.WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO;
                                allowed = freqs(wifi.getAllowedChannels(6, opGo));
                                usable = freqs(wifi.getUsableChannels(6, opGo));
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    int corrected = pickGoChannel(selected, local, remote, allowed, usable);
                    if (corrected != selected) {
                        p.setResult(corrected);
                        log("GO channel " + selected + "->" + corrected);
                    }
                } catch (Throwable t) {
                    log("GO channel err: " + t);
                }
            }
        };
        try {
            XposedHelpers.findAndHookMethod(p2p, "selectBestChannel",
                    int.class, int.class, boolean.class, boolean.class, hook);
            log("selectBestChannel hooked");
        } catch (Throwable t) {
            log("selectBestChannel unavailable (" + t + "), left to softcipher O0 hook");
        }
    }

    private static int[] freqs(List<?> channels) {
        if (channels == null) return null;
        int[] out = new int[channels.size()];
        for (int i = 0; i < channels.size(); i++) {
            try {
                out[i] = ((android.net.wifi.WifiAvailableChannel) channels.get(i)).getFrequencyMhz();
            } catch (Throwable t) {
                out[i] = 0;
            }
        }
        return out;
    }

    /** 选「系统允许 ∩ 可用」的 5GHz 信道；全都不行就退 149（5745MHz）。 */
    private static int pickGoChannel(int selected, int local, int remote, int[] allowed, int[] usable) {
        int selFreq = 5000 + selected * 5;
        if (freqOk(selFreq, allowed, usable)) return selected;
        if (freqOk(remote, allowed, usable)) return (remote - 5000) / 5;
        if (freqOk(local, allowed, usable)) return (local - 5000) / 5;
        if (allowed != null && usable != null) {
            for (int f : usable) {
                if (f >= 5745 && f <= 5825 && contains(allowed, f)) return (f - 5000) / 5;
            }
            for (int f : usable) {
                if (f >= 5180 && f <= 5885 && contains(allowed, f)) return (f - 5000) / 5;
            }
        }
        return selected < 149 ? 149 : selected;
    }

    private static boolean freqOk(int f, int[] allowed, int[] usable) {
        return f >= 5180 && f <= 5885 && contains(allowed, f) && contains(usable, f);
    }

    private static boolean contains(int[] arr, int v) {
        if (arr == null) return false;
        for (int x : arr) if (x == v) return true;
        return false;
    }

    // ------------------------------------------------------------------ 6) framework ufsId

    private static void hookVivoCommonService(ClassLoader cl, Map<String, String> cfg) {
        Class<?> vcs = XposedHelpers.findClassIfExists(CLS_VCS, cl);
        if (vcs == null) {
            log("VivoCommonService not found");
            return;
        }
        final boolean force = on(cfg, "csufsidforce");
        final String id = stableUfsId();
        try {
            XposedBridge.hookAllConstructors(vcs, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object cur = XposedHelpers.getObjectField(p.thisObject, "ufsId");
                        if (force || cur == null || String.valueOf(cur).trim().isEmpty()) {
                            XposedHelpers.setObjectField(p.thisObject, "ufsId", id);
                            log("VivoCommonService.ufsId <- " + id + " (force=" + force + ")");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(vcs, "doCommonJob", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (p.args == null || p.args.length == 0) return;
                        if (!"get_ufs_id".equals(String.valueOf(p.args[0]))) return;
                        Object res = p.getResult();
                        boolean empty = !(res instanceof String) || ((String) res).trim().isEmpty();
                        if (force || empty) p.setResult(id);
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("VivoCommonService hooked (force=" + force + ", id=" + id + ")");
        } catch (Throwable t) {
            log("hook VivoCommonService err: " + t);
        }
    }

    private static void hookSystemUtilsUfsid(ClassLoader cl) {
        final String id = stableUfsId();
        Class<?> su = XposedHelpers.findClassIfExists(CLS_SYSUTILS, cl);
        if (su == null) return;
        XC_MethodHook h = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object r = p.getResult();
                if (!(r instanceof String) || ((String) r).trim().isEmpty()) p.setResult(id);
            }
        };
        int n = 0;
        for (String m : new String[]{"getUfsid", "getUfsId", "getEmmcId"}) {
            try {
                XposedBridge.hookAllMethods(su, m, h);
                n++;
            } catch (Throwable ignored) {
            }
        }
        if (n > 0) log("SystemUtils ufsid hooked (" + n + " names)");
    }

    /**
     * 与 com.launcheranim.probe.LauncherAnimProbe#ufsidValue() 完全同一份算法，
     * 保证「框架 / 账号 / 云服务 / 设置」看到的是同一个 40 位大写 SHA-1。
     *
     * 2026-11-24：改成**持久化**。首次生成后写盘（0600，纯 ASCII），之后所有进程 /
     * 重启都读同一个值；只有文件缺失才生成。写失败退回进程内稳定值并记日志。
     */
    private static String stableUfsId() {
        String v = fallbackUfsId;
        if (v != null) return v;
        synchronized (CommShareOos7Hooks.class) {
            if (fallbackUfsId != null) return fallbackUfsId;

            Map<String, String> c = cfg();
            final boolean verbose = on(c, "csufsidlog");
            java.util.List<String> cands = new java.util.ArrayList<String>();
            String custom = c.get("csufsidfile");
            if (custom != null && custom.length() > 0) cands.add(custom);
            if (!cands.contains(UFSID_PRIMARY)) cands.add(UFSID_PRIMARY);
            if (!cands.contains(UFSID_MIRROR)) cands.add(UFSID_MIRROR);

            // 1) 已存在就只读，绝不覆盖
            for (String p : cands) {
                String s = readIdFile(p);
                if (s != null) {
                    fallbackUfsId = s;
                    if (verbose) log("csufsid read from " + p + " = " + s);
                    return s;
                }
            }

            // 2) 缺失才生成，然后按候选顺序落盘（先主路径，再镜像）
            String gen = computeUfsId();
            String wrotePath = null;
            for (String p : cands) {
                if (writeIdFile(p, gen, UFSID_MIRROR.equals(p))) {
                    wrotePath = p;
                    break;
                }
            }
            if (wrotePath != null && !UFSID_MIRROR.equals(wrotePath)
                    && writeIdFile(UFSID_MIRROR, gen, true)) {
                if (verbose) log("csufsid mirrored -> " + UFSID_MIRROR);
            }
            if (wrotePath == null) {
                log("csufsid WARN no writable path, in-process stable only = " + gen);
            } else if (verbose) {
                log("csufsid generated -> " + wrotePath + " = " + gen);
            }
            fallbackUfsId = gen;
            return gen;
        }
    }

    private static boolean validId(String s) {
        return s != null && s.length() >= 8 && s.length() <= 128;
    }

    private static String readIdFile(String path) {
        if (path == null) return null;
        File f = new File(path);
        try {
            if (!f.isFile() || !f.canRead()) return null;
            long len = f.length();
            if (len <= 0 || len > 256) return null;
            InputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n <= 0) return null;
                String s = new String(buf, 0, n, "UTF-8").trim();
                return validId(s) ? s : null;
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean writeIdFile(String path, String id, boolean worldReadable) {
        if (path == null) return false;
        FileOutputStream out = null;
        try {
            File f = new File(path);
            File dir = f.getParentFile();
            if (dir != null && !dir.isDirectory()) return false;
            out = new FileOutputStream(f, false);
            out.write((id + "\n").getBytes("UTF-8"));
            out.flush();
            out.close();
            out = null;
            if (!worldReadable) {
                f.setReadable(false, false);
                f.setWritable(false, false);
            }
            f.setReadable(true, !worldReadable);   // 0600 或 0644
            f.setWritable(true, true);
            return f.length() > 0;
        } catch (Throwable t) {
            return false;
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String computeUfsId() {
        StringBuilder sb = new StringBuilder();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(("vivo-ufsid|" + android.os.Build.SERIAL + "|"
                    + android.os.Build.MODEL + "|" + android.os.Build.FINGERPRINT).getBytes("UTF-8"));
            for (byte b : d) sb.append(String.format("%02X", b));
        } catch (Throwable t) {
            sb.setLength(0);
            sb.append("0123456789ABCDEF0123456789ABCDEF01234567");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ 7) 可选：防偷跑流量

    private static void hookCloudWifiOnlySync(ClassLoader cl) {
        try {
            Class<?> syncCtrl = XposedHelpers.findClassIfExists("hb.e", cl);
            final Class<?> netUtil = XposedHelpers.findClassIfExists("com.bbk.cloud.common.library.util.i3", cl);
            if (syncCtrl == null || netUtil == null) return;
            XposedBridge.hookAllMethods(syncCtrl, "d", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        if (!Boolean.TRUE.equals(p.getResult())) return;
                        Context app = currentApp();
                        if (app == null) return;
                        Object isWifi = XposedHelpers.callStaticMethod(netUtil, "f", app);
                        if (Boolean.FALSE.equals(isWifi)) p.setResult(Boolean.FALSE);
                    } catch (Throwable ignored) {
                    }
                }
            });
            log("bbk.cloud wifi-only auto sync hooked");
        } catch (Throwable t) {
            log("hookCloudWifiOnlySync err: " + t);
        }
    }

    private static void hookGalleryMobileSync(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("com.vivo.cloud_api.utils.SyncConfigUtils", cl);
        if (c == null) return;
        try {
            XposedBridge.hookAllMethods(c, "isAllowUpdateWithMobileNet",
                    XC_MethodReplacement.returnConstant(Boolean.FALSE));
            log("gallery mobile sync blocked");
        } catch (Throwable t) {
            log("hookGalleryMobileSync err: " + t);
        }
    }

    private static Context currentApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            return (Context) at.getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ cfg / util

    private static volatile Map<String, String> cached;

    private static Map<String, String> cfg() {
        Map<String, String> m = cached;
        if (m != null) return m;
        m = new HashMap<String, String>();
        // 顺序 = 优先级从低到高：/data/local/tmp/lafix.cfg 是发布种子里的大杂烩
        // （里面 cs*=0 表示「不预置通信共享」），/data/system/tb710_commshare.cfg
        // 是通信共享专用 cfg，必须能覆盖它，所以放在后面加载。
        for (String path : new String[]{CFG_LAFIX, CFG_MAIN}) {
            File f = new File(path);
            if (!f.exists()) continue;
            BufferedReader br = null;
            try {
                br = new BufferedReader(new FileReader(f));
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    // 刷机种子 cfg 带 UTF-8 BOM 时首行键会变成 "\uFEFFkey"
                    while (line.length() > 0
                            && (line.charAt(0) == '\uFEFF' || line.charAt(0) == '\u200B')) {
                        line = line.substring(1).trim();
                    }
                    if (line.length() == 0 || line.startsWith("#")) continue;
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    m.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            } catch (Throwable ignored) {
            } finally {
                try {
                    if (br != null) br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        cached = m;
        return m;
    }

    private static boolean on(Map<String, String> cfg, String key) {
        return !"0".equals(cfg.get(key));
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : (o == null ? null : String.valueOf(o));
    }

    private static int num(Object o, int def) {
        if (o instanceof Integer) return (Integer) o;
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o).trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i(LOG_TAG, s);
        } catch (Throwable ignored) {
        }
    }
}
