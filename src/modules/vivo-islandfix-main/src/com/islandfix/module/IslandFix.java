package com.islandfix.module;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.MediaMetadata;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 原子岛媒体会话解锁 —— LSPosed / Xposed 模块（Pad3 / OriginOS 6 HD 适配版）
 *
 * 原版针对 PD2352B_A_16.2.17.0.W10（类名 s4.m0 / utils.d / MusicWidgetMixService.n0），
 * 不同 ROM 版本间类名与调用链差异很大，
 * 原版 hook 全部落空 ⇒ 第三方播放器（Salt Player 等）不出岛。本文件按本机反编译结果重写。
 *
 * 本机数据链（com.vivo.musicwidgetmix = 音乐卡片数据源）：
 *   vivo framework AudioFeatures "TrackState:pid=;streamType=;playState=;uid="
 *     -> MainApplication$<anon>.onCallback()            解析状态
 *        -> utils.b.B(ctx,uid)                          取进程/包名
 *        -> 闸门① utils.b.L(ctx,pkg)                    白名单 f11860a ← 不过就只进 f6375k（忽略表）
 *           -> MainApplication.d0(pkg,state,..)         -> 消息 6
 *              -> SourceChangeEvent -> MusicWidgetMixService
 *                 -> 闸门② MusicWidgetMixService.Y(pkg)   !MainApplication.E.get(pkg) ⇒ 造控制器
 *                    -> controller.a2.a() -> w1         通用 MediaSession 控制器
 *                       -> utils.q.c() -> MediaMetadata -> utils.l.n() 封面/标题/进度
 *  岛侧（同一 APK 内的 IslandNotificationManager）：
 *     p3.a.z(pkg) / p3.a.t(type,from)
 *        -> 闸门③ p3.u.a().c().contains(pkg)            白名单 f11863d ← 不过直接 return / cancel(210)
 *           -> NotificationManager.notify(10001, 带 notification.superx.islandNotify 的通知)
 *
 * 三个闸门背后都是 p3.u（单例，三个 ArrayList：d()=f11860a、c()=f11863d、b()=f11861b），
 * 所以只要把目标包塞进这三个 List，再兜一层 utils.b.L()，链路即可打通。
 *
 * 纯运行时 Hook：不改 APK、不写分区。
 */
public class IslandFix implements IXposedHookLoadPackage {

    private static final String TAG = "IslandFix";

    /** 需要放行的目标应用（ALLOW_ALL=false 时生效）。 */
    private static final String[] TARGET_PKGS = {
            "com.salt.music",
            "com.example.piliplus",
    };

    /** true = 任意已安装应用放行（彻底解除白名单）；false = 仅 TARGET_PKGS。 */
    private static final boolean ALLOW_ALL = true;

    /** 详细日志（logcat 标签 IslandFix）。 */
    private static final boolean VERBOSE = true;

    /**
     * 诊断开关：打开时会把 vivo 自己的日志（VLog / LogUtils）镜像到 logcat、
     * 并打印每次拖放移动。功能已验收，默认关闭，避免刷日志。
     */
    private static final boolean DEBUG_PROBE = false;

    private static final String PKG_MUSIC_MIX = "com.vivo.musicwidgetmix";

    private static final String CLS_WHITELIST_HOLDER = "p3.u";
    private static final String CLS_APP_UTILS = "com.vivo.musicwidgetmix.utils.b";
    private static final String CLS_ISLAND_MGR = "p3.a";
    private static final String CLS_MAIN_APP = "com.vivo.musicwidgetmix.MainApplication";
    private static final String CLS_SERVICE = "com.vivo.musicwidgetmix.service.MusicWidgetMixService";
    private static final String CLS_CTRL_GENERIC = "com.vivo.musicwidgetmix.controller.w1";

    private static volatile Context sAppContext;
    private static volatile List<String> sAllowPkgs;
    private static final Set<Object> sPatchedLists =
            Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        if (PKG_SYSTEMUI.equals(lpparam.packageName)) {
            log("load pkg=" + lpparam.packageName + " process=" + lpparam.processName);
            if (DEBUG_PROBE) {
                hookSystemUiProbes(lpparam.classLoader);
            }
            return;
        }
        if (PKG_DRAGDROP.equals(lpparam.packageName)) {
            log("load pkg=" + lpparam.packageName + " process=" + lpparam.processName);
            hookDragDropLogs(lpparam.classLoader);
            return;
        }
        if ("android".equals(lpparam.packageName)) {
            log("load pkg=android process=" + lpparam.processName);
            hookSystemServerDragProbes(lpparam.classLoader);
            return;
        }
        if (!PKG_MUSIC_MIX.equals(lpparam.packageName)) {
            return;
        }

        log("load pkg=" + lpparam.packageName + " process=" + lpparam.processName);

        hookApplicationContext(lpparam.classLoader);
        hookWhitelists(lpparam.classLoader);
        hookPredicates(lpparam.classLoader);
        hookIslandManager(lpparam.classLoader);
        hookService(lpparam.classLoader);
        hookController(lpparam.classLoader);
    }

    /* ================== system_server 侧：拖放悬停（拖放直达）探针 ================== */

    private void hookSystemServerDragProbes(ClassLoader cl) {
        hookSdkLogger(cl);

        // 谁往 GDD 发了什么（只关心 106/107/108），以及 send 有没有抛异常
        try {
            XposedHelpers.findAndHookMethod(android.os.Messenger.class, "send",
                    android.os.Message.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            android.os.Message m = (android.os.Message) param.args[0];
                            if (m != null && (m.what == 107 || m.what == 106 || m.what == 108)) {
                                if (sSendLog++ < 8) {
                                    log("Messenger.send what=" + m.what
                                            + " caller=" + caller());
                                }
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.hasThrowable()) {
                                log("Messenger.send threw: " + param.getThrowable());
                            }
                        }
                    });
            log("hooked Messenger.send");
        } catch (Throwable t) {
            log("hook Messenger.send failed: " + t);
        }

        final String[] dm = {"onDragStart", "onDragMove", "onDragEnd", "initDropService",
                "registerDropHoverCallback", "registerDropAnimationCallback", "onDropUpStart"};
        Class<?> mgr = XposedHelpers.findClassIfExists("com.vivo.vdragdrop.manager.DropManager", cl);
        if (mgr != null) {
            for (final String m : dm) {
                try {
                    XposedBridge.hookAllMethods(mgr, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            String name = param.method.getName();
                            if ("onDragStart".equals(name)) {
                                sMoveLog = 0;
                                sMoveLog2 = 0;
                            }
                            if ("onDragMove".equals(name) && sMoveLog++ > 4) {
                                return;
                            }
                            log("DropManager." + name + " args=" + summarize(param.args));
                        }
                    });
                } catch (Throwable t) {
                    log("hook DropManager." + m + " failed: " + t);
                }
            }
            log("hooked DropManager probes");
        } else {
            log("DropManager absent in system_server");
        }

        Class<?> proxy = XposedHelpers.findClassIfExists("com.vivo.vdragdrop.DropClientProxy", cl);
        if (proxy != null) {
            for (final String m : new String[]{"requestOnDragEnd", "onDropUpStart"}) {
                try {
                    XposedBridge.hookAllMethods(proxy, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            log("DropClientProxy." + param.method.getName()
                                    + " args=" + summarize(param.args));
                        }
                    });
                } catch (Throwable t) {
                    log("hook DropClientProxy." + m + " failed: " + t);
                }
            }

            // ★ 拖放直达的真正闸门：
            //   requestOnDragMove() 里写着 if (mService != null && isSupportTransIsland) 才发 107(悬停)；
            //   而 isSupportTransIsland 只在「一次 105 响应」之后才被置 true，
            //   也就是拖动过程中的第一次拖动永远为 false ⇒ GlobalDragDrop 收不到坐标 ⇒ 岛不出。
            //   这里在每次 requestOnDragMove 之前把它强制置 true。
            try {
                XposedBridge.hookAllMethods(proxy, "requestOnDragMove", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object flag = XposedHelpers.getObjectField(param.thisObject,
                                    "isSupportTransIsland");
                            Object svc = XposedHelpers.getObjectField(param.thisObject, "mService");
                            if (!Boolean.TRUE.equals(flag)) {
                                XposedHelpers.setObjectField(param.thisObject,
                                        "isSupportTransIsland", Boolean.TRUE);
                            }
                            if (sMoveLog2++ < 3) {
                                log("requestOnDragMove flag was=" + flag
                                        + " service=" + (svc != null) + " -> forced true");
                            }
                            // 实测：闸门放开后 GDD 仍收不到 107。这里再手工发一条同样的 107，
                            // 用来判断是「通道不通」还是「vivo 自己没发」。
                            // 注意：手工消息没有 replyTo，GDD 回包会 NPE 崩掉，所以只在诊断时开。
                            if (MANUAL_HOVER && svc instanceof android.os.Messenger
                                    && param.args[0] instanceof android.os.Bundle) {
                                sendManualHover((android.os.Messenger) svc,
                                        (android.os.Bundle) param.args[0]);
                            }
                        } catch (Throwable t) {
                            log("force island flag failed: " + t);
                        }
                    }
                });
                log("hooked DropClientProxy.requestOnDragMove (island flag forced)");
            } catch (Throwable t) {
                log("hook DropClientProxy.requestOnDragMove failed: " + t);
            }
            log("hooked DropClientProxy probes");
        }
    }

    private static final boolean s_verboseDrag = false;
    /** 诊断用：手工补发 107（缺 replyTo 会让 GDD 崩，平时必须关）。 */
    private static final boolean MANUAL_HOVER = false;
    private static int sMoveLog = 0;
    private static int sMoveLog2 = 0;
    private static int sManualHover = 0;

    /** 按 DropClientProxy 的格式自己拼一条 107(hover) 发给 GlobalDragDrop。 */
    private static void sendManualHover(android.os.Messenger svc, android.os.Bundle src) {
        try {
            android.os.Bundle b = new android.os.Bundle();
            b.putFloat("widget_location_x", src.getFloat("location_x", 0f));
            b.putFloat("widget_location_y", src.getFloat("location_y", 0f));
            b.putCharSequence("widget_activity_name_key", src.getString("activityName", ""));
            b.putCharSequence("widget_trigger_package_key",
                    src.getString("triggerPackageName", ""));
            b.putInt("widget_user_id", src.getInt("move_userid", -1));
            android.os.Message m = android.os.Message.obtain((android.os.Handler) null, 107);
            m.setData(b);
            svc.send(m);
            if (sManualHover++ < 3) {
                log("manual 107 sent ok x=" + b.getFloat("widget_location_x")
                        + " y=" + b.getFloat("widget_location_y"));
            }
        } catch (Throwable t) {
            if (sManualHover++ < 6) {
                log("manual 107 send failed: " + t);
            }
        }
    }

    /** 把 vivo 的 Logger（可能被开关吞掉）镜像到 logcat。 */
    private void hookSdkLogger(ClassLoader cl) {
        Class<?> lg = XposedHelpers.findClassIfExists("com.vivo.vdragdrop.util.Logger", cl);
        if (lg == null) {
            log("(absent) com.vivo.vdragdrop.util.Logger");
            return;
        }
        for (final String n : new String[]{"d", "i", "w", "e"}) {
            try {
                XposedBridge.hookAllMethods(lg, n, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (sSdkLog++ > 3000) {
                            return;
                        }
                        Object[] a = param.args;
                        if (a == null || a.length < 2) {
                            return;
                        }
                        Log.i("IslandFix/SDK", n + "/" + a[0] + ": " + a[1]);
                    }
                });
            } catch (Throwable t) {
                log("hook Logger." + n + " failed: " + t);
            }
        }
        log("hooked DragDrop SDK Logger");
    }

    private static int sSdkLog = 0;
    private static int sSendLog = 0;

    private static String caller() {
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            for (StackTraceElement e : st) {
                String cn = e.getClassName();
                if (cn.contains("Xposed") || cn.contains("IslandFix") || cn.contains("Bridge")) {
                    continue;
                }
                return cn + "#" + e.getMethodName();
            }
        } catch (Throwable ignore) {
        }
        return "?";
    }

    /** 把 hook 参数压成一行（Bundle 只取坐标这类关键字段）。 */
    private static String summarize(Object[] args) {
        if (args == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("[").append(args.length).append("]{");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            Object a = args[i];
            if (a instanceof android.os.Bundle) {
                android.os.Bundle b = (android.os.Bundle) a;
                sb.append("Bundle{");
                for (String k : b.keySet()) {
                    try {
                        Object v = b.get(k);
                        if (v instanceof android.content.ClipData) {
                            sb.append(k).append("=Clip, ");
                        } else if (k.toLowerCase().contains("location")
                                || k.toLowerCase().contains("user")
                                || k.toLowerCase().contains("package")
                                || k.toLowerCase().contains("rect")) {
                            sb.append(k).append('=').append(v).append(", ");
                        }
                    } catch (Throwable ignore) {
                    }
                }
                sb.append('}');
            } else if (a instanceof android.view.DragEvent) {
                android.view.DragEvent d = (android.view.DragEvent) a;
                sb.append("DragEvent{act=").append(d.getAction())
                        .append(", x=").append(d.getX()).append(", y=").append(d.getY()).append('}');
            } else {
                String s = String.valueOf(a);
                sb.append(s.length() > 60 ? s.substring(0, 60) + "..." : s);
            }
        }
        sb.append('}');
        return sb.toString();
    }

    /* ================== SystemUI 侧探针（只看不拦，诊断拖放直达） ================== */

    private static final String PKG_SYSTEMUI = "com.android.systemui";
    private static final String PKG_DRAGDROP = "com.vivo.globaldragdrop";

    /**
     * 拖放直达（GlobalDragDrop）自己的日志走 vivo.util.VLog，在用户版系统里基本被吞掉。
     * 这里把它的 LogUtils 静态方法重新贴到 logcat（tag=IslandFix/GDD），
     * 这样就能看到「拖到顶部 → 为什么不出岛」的真实判断过程。
     */
    private static int sGddLogCount = 0;

    /** 拖放直达（转场岛）：放开 GDD 自己的“设备不支持”判定。 */
    private void hookDragDropSystemUtils(ClassLoader cl) {
    // ★ 拖放直达（转场岛）在本机被 GDD 自己关掉的原因：
    //   SystemUtils.isSupport(ctx) = isSystemSupportIsland && ram>4 && !islandDisable && isRelevantApkSupport
    //   实测后两项里 isRelevantApkSupport=false（Pad 上 VersionUtils.isAssistantPadV1() 不达标），
    //   IslandStrategy 直接打印 "isSupportTransIsland = false" 就不出岛。
    //   这里把这条门放开。
    Class<?> su = XposedHelpers.findClassIfExists(
            "com.vivo.common.dragdrop.utils.SystemUtils", cl);
    if (su != null) {
        try {
            XposedBridge.hookAllMethods(su, "isRelevantApkSupport", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!Boolean.TRUE.equals(param.getResult())) {
                        param.setResult(Boolean.TRUE);
                        log("isRelevantApkSupport false -> true");
                    }
                }
            });
            log("hooked SystemUtils.isRelevantApkSupport");
        } catch (Throwable t) {
            log("hook isRelevantApkSupport failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(su, "islandDisable", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(param.getResult())) {
                        param.setResult(Boolean.FALSE);
                        log("islandDisable true -> false");
                    }
                }
            });
            log("hooked SystemUtils.islandDisable");
        } catch (Throwable t) {
            log("hook islandDisable failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(su, "isSupport", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!Boolean.TRUE.equals(param.getResult())) {
                                param.setResult(Boolean.TRUE);
                                log("SystemUtils.isSupport false -> true");
                            }
                        }
                    });
            log("hooked SystemUtils.isSupport");
        } catch (Throwable t) {
            log("hook isSupport failed: " + t);
        }
    } else {
        log("(absent) com.vivo.common.dragdrop.utils.SystemUtils");
    }
    }

    private void hookDragDropLogs(ClassLoader cl) {
        if (!DEBUG_PROBE) {
            hookDragDropSystemUtils(cl);
            return;
        }
        Class<?> lu = XposedHelpers.findClassIfExists(
                "com.vivo.common.dragdrop.utils.LogUtils", cl);
        if (lu == null) {
            log("LogUtils missing in dragdrop");
            return;
        }
        for (final String name : new String[]{"d", "i", "w", "e", "v"}) {
            try {
                XposedBridge.hookAllMethods(lu, name, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (sGddLogCount > 4000) {
                            return;
                        }
                        sGddLogCount++;
                        Object[] a = param.args;
                        if (a == null || a.length < 2) {
                            return;
                        }
                        String tag = String.valueOf(a[0]);
                        String msg = String.valueOf(a[1]);
                        Log.i("IslandFix/GDD", name + "/" + tag + ": " + msg);
                    }
                });
            } catch (Throwable t) {
                log("hook LogUtils." + name + " failed: " + t);
            }
        }
        log("hooked GlobalDragDrop LogUtils");

        // LogUtils.d/i/w/e 很可能被 R8 内联，真正落地的是 vivo.util.VLog —— 直接拦这里
        Class<?> vlog = XposedHelpers.findClassIfExists("vivo.util.VLog", cl);
        if (vlog == null) {
            log("vivo.util.VLog missing");
            return;
        }
        for (final String name : new String[]{"d", "i", "w", "e", "v"}) {
            try {
                XposedBridge.hookAllMethods(vlog, name, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (sGddLogCount > 6000) {
                            return;
                        }
                        sGddLogCount++;
                        Object[] a = param.args;
                        if (a == null || a.length < 2) {
                            return;
                        }
                        Log.i("IslandFix/VLOG", name + "/" + a[0] + ": " + a[1]);
                    }
                });
            } catch (Throwable t) {
                log("hook VLog." + name + " failed: " + t);
            }
        }
        log("hooked vivo.util.VLog");

        // DropService 的 Messenger 入口：到底收到了哪些 what（106/107/108…）
        Class<?> handler = XposedHelpers.findClassIfExists("com.vivo.dragdrop.service.g", cl);
        if (handler != null) {
            try {
                XposedBridge.hookAllMethods(handler, "handleMessage", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Object m = param.args != null && param.args.length > 0 ? param.args[0] : null;
                        int what = -1;
                        if (m instanceof android.os.Message) {
                            what = ((android.os.Message) m).what;
                        }
                        if (what == 107) {
                            if (sMsg107++ < 3) {
                                log("GDD recv what=107 (hover) #" + sMsg107);
                            }
                        } else {
                            log("GDD recv what=" + what);
                        }
                    }
                });
                log("hooked DropService.handleMessage");
            } catch (Throwable t) {
                log("hook DropService.handleMessage failed: " + t);
            }
        }
    }

    private static int sMsg107 = 0;

    private void hookSystemUiProbes(ClassLoader cl) {
        Class<?> injector = XposedHelpers.findClassIfExists(
                "com.vivo.systemui.plugin.VivoStatusBarIsLandInjector", cl);
        if (injector != null) {
            for (final String m : new String[]{
                    "notifyTransIslandShowing", "onTransIslandWidthChangedListener",
                    "notifyIslandTouchableRegion", "onIslandWidthChangedListener",
                    "notifyForceShowCard", "notifyIslandToNoneForTrans"}) {
                try {
                    XposedBridge.hookAllMethods(injector, m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            StringBuilder sb = new StringBuilder("island.")
                                    .append(param.method.getName()).append('(');
                            Object[] a = param.args;
                            for (int i = 0; a != null && i < a.length; i++) {
                                if (i > 0) {
                                    sb.append(',');
                                }
                                sb.append(a[i]);
                            }
                            sb.append(')');
                            log(sb.toString());
                        }
                    });
                } catch (Throwable t) {
                    log("hook injector." + m + " failed: " + t);
                }
            }
            log("hooked VivoStatusBarIsLandInjector probes");
        } else {
            log("VivoStatusBarIsLandInjector missing in SystemUI");
        }

        Class<?> svc = XposedHelpers.findClassIfExists(
                "com.vivo.systemui.island.SystemUIIslandService", cl);
        if (svc != null) {
            try {
                XposedBridge.hookAllMethods(svc, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        log("SystemUIIslandService.onCreate");
                    }
                });
                log("hooked SystemUIIslandService.onCreate");
            } catch (Throwable t) {
                log("hook SystemUIIslandService failed: " + t);
            }
        }

        Class<?> policy = XposedHelpers.findClassIfExists(
                "com.vivo.systemui.statusbar.island.StatusIslandPolicy", cl);
        if (policy != null) {
            try {
                XposedBridge.hookAllMethods(policy, "onStateChanged", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        log("policy.onStateChanged(" + param.args[0] + "," + param.args[1] + ")");
                    }
                });
                log("hooked StatusIslandPolicy.onStateChanged");
            } catch (Throwable t) {
                log("hook StatusIslandPolicy failed: " + t);
            }
        }

        // 拖放链路：WMShell 的拖动监听（类可能不在本进程/APK 里，找不到就跳过）
        for (String cls : new String[]{
                "com.android.wm.shell.draganddrop.GlobalDragListener",
                "com.android.wm.shell.draganddrop.DragAndDropController"}) {
            Class<?> c = XposedHelpers.findClassIfExists(cls, cl);
            if (c == null) {
                log("(absent) " + cls);
                continue;
            }
            try {
                XposedBridge.hookAllMethods(c, "onDragStart", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        log("drag.onDragStart args=" + java.util.Arrays.toString(param.args));
                    }
                });
                log("hooked " + cls + ".onDragStart");
            } catch (Throwable t) {
                log("hook " + cls + " failed: " + t);
            }
        }
    }

    /* ================== 拿 Context，用于枚举已安装应用 ================== */

    private void hookApplicationContext(final ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Context ctx = (Context) param.thisObject;
                    sAppContext = ctx.getApplicationContext() != null
                            ? ctx.getApplicationContext() : ctx;
                    log("app context ready: " + sAppContext.getPackageName());
                }
            });
        } catch (Throwable t) {
            log("hook Application.onCreate failed: " + t);
        }
    }

    /* ================== 闸门①②③：p3.u 的三个白名单 ================== */

    private void hookWhitelists(final ClassLoader cl) {
        Class<?> holder = XposedHelpers.findClassIfExists(CLS_WHITELIST_HOLDER, cl);
        if (holder == null) {
            log("class " + CLS_WHITELIST_HOLDER + " missing -> whitelist hooks skipped");
            return;
        }
        for (final String name : new String[]{"b", "c", "d"}) {
            try {
                XposedHelpers.findAndHookMethod(holder, name, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        mergeWhitelist(name, param.getResult());
                    }
                });
                log("hooked " + CLS_WHITELIST_HOLDER + "." + name + "()");
            } catch (Throwable t) {
                log("hook " + CLS_WHITELIST_HOLDER + "." + name + " failed: " + t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeWhitelist(String getter, Object result) {
        if (!(result instanceof List)) {
            return;
        }
        List<Object> list = (List<Object>) result;
        List<String> extra = allowPkgs();
        if (extra.isEmpty()) {
            return;
        }
        // 已处理过的 List 不重复加（p3.u 的 List 是常驻实例，每次 getter 都返回同一个）
        if (sPatchedLists.contains(list)) {
            return;
        }
        try {
            list.addAll(extra);
            sPatchedLists.add(list);
            log("whitelist " + getter + "() += " + extra.size() + " pkgs -> size=" + list.size());
        } catch (Throwable t) {
            log("whitelist " + getter + "() merge failed: " + t);
        }
    }

    private static List<String> allowPkgs() {
        List<String> cached = sAllowPkgs;
        if (cached != null) {
            return cached;
        }
        List<String> out = new ArrayList<String>();
        if (ALLOW_ALL) {
            Context ctx = sAppContext;
            if (ctx != null) {
                try {
                    PackageManager pm = ctx.getPackageManager();
                    List<ApplicationInfo> apps = pm.getInstalledApplications(0);
                    for (ApplicationInfo ai : apps) {
                        if (ai == null || ai.packageName == null) {
                            continue;
                        }
                        String p = ai.packageName;
                        // 系统壳/桌面/输入法这类不参与音乐卡片，加了只会让列表变脏
                        if (p.equals("android") || p.equals("com.android.systemui")
                                || p.equals("com.android.settings") || p.startsWith("com.google.")) {
                            continue;
                        }
                        out.add(p);
                    }
                } catch (Throwable t) {
                    log("enum installed pkgs failed: " + t);
                }
            } else {
                log("ctx not ready yet, fallback to TARGET_PKGS");
            }
        }
        if (out.isEmpty()) {
            for (String p : TARGET_PKGS) {
                out.add(p);
            }
        }
        sAllowPkgs = out;
        log("allow list built: " + out.size() + " pkgs");
        return out;
    }

    /* ================== 闸门①直接判定：utils.b.L / K ================== */

    private void hookPredicates(final ClassLoader cl) {
        Class<?> utils = XposedHelpers.findClassIfExists(CLS_APP_UTILS, cl);
        if (utils == null) {
            log("class " + CLS_APP_UTILS + " missing -> predicate hooks skipped");
            return;
        }

        // L(ctx,pkg) = 是否在白名单（TrackState 分支的准入）
        try {
            XposedHelpers.findAndHookMethod(utils, "L", Context.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object pkgArg = param.args[1];
                            if (!(pkgArg instanceof String)) {
                                return;
                            }
                            String pkg = (String) pkgArg;
                            if (!isAllowed(pkg) || Boolean.TRUE.equals(param.getResult())) {
                                return;
                            }
                            param.setResult(Boolean.TRUE);
                            log("L(" + pkg + ") false -> true");
                        }
                    });
            log("hooked " + CLS_APP_UTILS + ".L(Context,String)");
        } catch (Throwable t) {
            log("hook utils.b.L failed: " + t);
        }

        // K(ctx,pkg) = 命中 music_black_list（黑名单）
        try {
            XposedHelpers.findAndHookMethod(utils, "K", Context.class, String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object pkgArg = param.args[1];
                            if (!(pkgArg instanceof String)) {
                                return;
                            }
                            String pkg = (String) pkgArg;
                            if (isAllowed(pkg) && Boolean.TRUE.equals(param.getResult())) {
                                param.setResult(Boolean.FALSE);
                                log("K(" + pkg + ") true -> false (blacklist bypass)");
                            }
                        }
                    });
            log("hooked " + CLS_APP_UTILS + ".K(Context,String)");
        } catch (Throwable t) {
            log("hook utils.b.K failed: " + t);
        }
    }

    /* ================== 岛侧：p3.a 的 z()/t() ================== */

    private void hookIslandManager(final ClassLoader cl) {
        Class<?> mgr = XposedHelpers.findClassIfExists(CLS_ISLAND_MGR, cl);
        if (mgr == null) {
            log("class " + CLS_ISLAND_MGR + " missing -> island manager hooks skipped");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(mgr, "z", String.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (VERBOSE) {
                        log("island.z(pkg=" + param.args[0] + ")");
                    }
                }
            });
            log("hooked p3.a.z(String)");
        } catch (Throwable t) {
            log("hook p3.a.z failed: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(mgr, "t", int.class, int.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (VERBOSE) {
                        log("island.t(type=" + param.args[0] + ", from=" + param.args[1] + ")");
                    }
                }
            });
            log("hooked p3.a.t(int,int)");
        } catch (Throwable t) {
            log("hook p3.a.t failed: " + t);
        }
    }

    /* ================== 服务侧：闸门② 与派发 ================== */

    private void hookService(final ClassLoader cl) {
        Class<?> svc = XposedHelpers.findClassIfExists(CLS_SERVICE, cl);
        if (svc == null) {
            log("class " + CLS_SERVICE + " missing -> service hooks skipped");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(svc, "Y", String.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object pkgArg = param.args[0];
                    if (!(pkgArg instanceof String)) {
                        return;
                    }
                    String pkg = (String) pkgArg;
                    if (VERBOSE) {
                        log("service.Y(" + pkg + ") -> " + param.getResult()
                                + " (true=跳过控制器)");
                    }
                    // Y() = !MainApplication.E.get(pkg)：true 表示"该包不需要控制器"。
                    // 白名单放开以后 utils.b.a() 会把目标包也塞进 E 且值为 false，
                    // 于是 Y 变 true ⇒ 不出封面/进度、按钮也没人处理。这里强制放行。
                    if (isAllowed(pkg) && Boolean.TRUE.equals(param.getResult())) {
                        param.setResult(Boolean.FALSE);
                        log("service.Y(" + pkg + ") true -> false (controller unblocked)");
                    }
                }
            });
            log("hooked service.Y(String)");
        } catch (Throwable t) {
            log("hook service.Y failed: " + t);
        }
    }

    /* ================== 控制器：元数据落地 ================== */

    private void hookController(final ClassLoader cl) {
        Class<?> mainApp = XposedHelpers.findClassIfExists(CLS_MAIN_APP, cl);
        if (mainApp != null) {
            try {
                XposedHelpers.findAndHookMethod(mainApp, "d0",
                        String.class, int.class, int.class, int.class, new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                log("sourceChange pkg=" + param.args[0] + " state=" + param.args[1]);
                            }
                        });
                log("hooked MainApplication.d0");
            } catch (Throwable t) {
                log("hook MainApplication.d0 failed: " + t);
            }
        }

        // 控制器工厂：确认给目标包造出了哪种适配器
        final Class<?> factory = XposedHelpers.findClassIfExists(
                "com.vivo.musicwidgetmix.controller.a2", cl);
        if (factory != null) {
            try {
                XposedBridge.hookAllMethods(factory, "a", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object[] args = param.args;
                        Object pkg = (args != null && args.length > 2) ? args[2] : null;
                        Object r = param.getResult();
                        log("factory " + param.method.getName() + "(args="
                                + (args == null ? 0 : args.length) + ", pkg=" + pkg + ") -> "
                                + (r == null ? "null" : r.getClass().getSimpleName()));
                    }
                });
                log("hooked a2.a*");
            } catch (Throwable t) {
                log("hook a2.a failed: " + t);
            }
        }

        // 取 MediaController（w1 的元数据来源）
        final Class<?> q = XposedHelpers.findClassIfExists(
                "com.vivo.musicwidgetmix.utils.q", cl);
        if (q != null) {
            try {
                XposedHelpers.findAndHookMethod(q, "c", Context.class, String.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                log("utils.q.c(" + param.args[1] + ") -> " + param.getResult());
                            }
                        });
                log("hooked utils.q.c");
            } catch (Throwable t) {
                log("hook utils.q.c failed: " + t);
            }
        }

        // 直接看 getActiveSessions 拿到了几个会话（空 = 没有通知监听权限）
        try {
            XposedHelpers.findAndHookMethod(android.media.session.MediaSessionManager.class,
                    "getActiveSessions", android.content.ComponentName.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object r = param.getResult();
                            StringBuilder sb = new StringBuilder("getActiveSessions -> ");
                            if (r instanceof List) {
                                List<?> l = (List<?>) r;
                                sb.append(l.size()).append(" [");
                                for (Object o : l) {
                                    try {
                                        sb.append(XposedHelpers.callMethod(o, "getPackageName"))
                                                .append(' ');
                                    } catch (Throwable ignore) {
                                    }
                                }
                                sb.append(']');
                            } else {
                                sb.append(r);
                            }
                            log(sb.toString());
                        }
                    });
            log("hooked MediaSessionManager.getActiveSessions");
        } catch (Throwable t) {
            log("hook getActiveSessions failed: " + t);
        }

        Class<?> w1 = XposedHelpers.findClassIfExists(CLS_CTRL_GENERIC, cl);
        if (w1 == null) {
            log("class " + CLS_CTRL_GENERIC + " missing -> metadata marker skipped");
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(w1, "U", MediaMetadata.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    MediaMetadata md = (MediaMetadata) param.args[0];
                    log("metadata -> title=" + (md == null ? "null"
                            : md.getString(MediaMetadata.METADATA_KEY_TITLE))
                            + ", artist=" + (md == null ? "null"
                            : md.getString(MediaMetadata.METADATA_KEY_ARTIST))
                            + ", duration=" + (md == null ? "-"
                            : String.valueOf(md.getLong(MediaMetadata.METADATA_KEY_DURATION))));
                }
            });
            log("hooked controller.w1.U(MediaMetadata)");
        } catch (Throwable t) {
            log("hook w1.U failed: " + t);
        }
    }

    /* ================== 工具 ================== */

    private static boolean isAllowed(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return false;
        }
        if (ALLOW_ALL) {
            return true;
        }
        for (String t : TARGET_PKGS) {
            if (t.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    private static void log(String msg) {
        Log.i(TAG, msg);
        if (VERBOSE) {
            XposedBridge.log(TAG + ": " + msg);
        }
    }
}
