package com.tb710.fixall;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import java.io.File;
import java.io.RandomAccessFile;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 全局图标规范化 + vivo 主题链路诊断（非桌面系统页面：设置>应用管理、最近任务、原子工作台、应用信息…）。
 *
 * 背景（取证结论）：
 *  1) Vector 2.2 注入正常，com.android.settings(uid 1000) 进程能加载本模块；
 *  2) 但 uid 1000 进程（system_app / system_server）读不了 /data/local/tmp（目录是
 *     shell_data_file，连 search 都被拒，chcon 单个文件无效），所以 cfg 有第二个回退路径
 *     /data/system/lafix.cfg（root 侧由 service.d 脚本同步）；
 *  3) 设置列表的图标控件是 com.vivo.settings.CommonImageView（android:id/icon），自绘 onDraw，
 *     图标 Bitmap 由 com.vivo.settings.ListViewImageLoader + IconRedrawManger.createIconBitmap 产出，
 *     不走 ImageView.setImageDrawable / PackageItemInfo.loadIcon 这条常规路径。
 *
 * cfg 读取顺序：/data/local/tmp/lafix.cfg → /data/system/lafix.cfg
 *   gicon=1          总开关
 *   giconscale=0.85  内缩比例（0.707 与桌面 lafx 的 iconsmartsize 一致）
 *   giconfull=0.45   判定「满版」的四边 alpha 覆盖率阈值
 *   giconlog=1       1 打印判定日志（每进程上限 80 条）
 *   gicontoast=1     1 在目标进程弹 Toast（证明模块注入成功）
 *   gicondiag=1      1 在 com.android.settings 里打印 vivo 主题/图标链路诊断（默认开）
 *   giconiv=1        ImageView 兜底挂点     giconbmp=1  Bitmap 内缩
 *   giconpii=0       对 PackageItemInfo.loadIcon 的 Drawable 包装（默认关：会被 vivo 重绘覆盖）
 */
public class GlobalIconNorm implements IXposedHookLoadPackage {

    private static final String TAG = "fixall[iconnorm]";
    private static final String[] CFG_PATHS = {
            "/data/local/tmp/lafix.cfg",
            "/data/system/lafix.cfg",
    };
    private static final AtomicInteger LOGCAP = new AtomicInteger();
    private static final AtomicInteger PATHCAP = new AtomicInteger();
    private static final AtomicInteger DRAWPROBE = new AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicBoolean INITDONE =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** 只在这些进程里生效（系统页面），避免影响其它 App 的图标语义 */
    private static final String[] PKGS = {
            "com.android.settings",
            "com.android.systemui",
            "com.vivo.recents",
            "com.vivo.smartmultiwindow",
            "com.vivo.updownslideservice",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.vivo.setupwizard",
            "com.android.providers.settings",
            "com.vivo.globalsearch",
            "com.vivo.safecenter",
            "com.vivo.game",
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp == null || lp.packageName == null) return;
            if (!inScope(lp.packageName)) return;
            String on = cfg("gicon");
            log("load pkg=" + lp.packageName + " process=" + lp.processName
                    + " cfg=" + (on == null ? "UNREADABLE" : "ok") + " gicon=" + on
                    + " scale=" + cfg("giconscale"));
            if (!cfgInt("gicon", 1)) return;
            hookLoaders(lp.classLoader);
            if (cfgInt("gicontoast", 0)) hookToast(lp);
            if ("com.android.settings".equals(lp.packageName) && cfgInt("gicondiag", 1)) {
                hookSettingsDiag(lp);
            }
            log("hooks installed pkg=" + lp.packageName);
        } catch (Throwable t) {
            log("handleLoadPackage failed: " + t);
        }
    }

    private static boolean inScope(String pkg) {
        for (String p : PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    // ═══════════ vivo 主题/图标重绘 诊断（只在 com.android.settings 进程里装） ═══════════

    /** Activity.onCreate + 延迟 2s 各打一次 vivo 主题/IconRedrawManger 状态；顺带全量打点取图链路 */
    private void hookSettingsDiag(final XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod("android.app.Activity", lp.classLoader, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                final android.content.Context ctx =
                                        (android.content.Context) param.thisObject;
                                dumpTheme(ctx, "onCreate/" + ctx.getClass().getSimpleName());
                                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                dumpTheme(ctx, "onCreate+2s");
                                                dumpIconViews((android.app.Activity) ctx, "onCreate+2s");
                                            }
                                        }, 2000);
                                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                dumpIconViews((android.app.Activity) ctx, "onCreate+5s");
                                            }
                                        }, 5000);
                            } catch (Throwable t) {
                                log("DIAG onCreate failed: " + t);
                            }
                        }
                    });
            log("settings diag installed");
        } catch (Throwable t) {
            log("hookSettingsDiag failed: " + t);
        }
        // 真正的取图链路：ListViewImageLoader / AsyncImageLoader / IconRedrawManger / CommonImageView
        traceClass(lp.classLoader, "com.vivo.settings.ListViewImageLoader");
        traceClass(lp.classLoader, "com.vivo.settings.AsyncImageLoader");
        traceClass(lp.classLoader, "com.vivo.content.IconRedrawManger");
        try {
            Class<?> civ = XposedHelpers.findClass("com.vivo.settings.CommonImageView", lp.classLoader);
            XposedHelpers.findAndHookMethod(civ, "onDraw", Canvas.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (PATHCAP.incrementAndGet() > 160) return;
                        Object self = param.thisObject;
                        Object bmp = getField(self, "mDefItemIcom");
                        Object loader = getField(self, "mListViewImageLoader");
                        log("CommonIV.onDraw defItem=" + describe(bmp)
                                + " loader=" + (loader == null ? "null" : loader.getClass().getSimpleName()));
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            dbg("CommonImageView.onDraw hook failed: " + t);
        }
        // Canvas.drawBitmap 探针：抓「到底谁在画这些图标位图」+ 位图尺寸/四边 alpha（带调用栈）
        // 注意：硬件加速下 app 侧拿到的是 RecordingCanvas，它 override 了 drawBitmap，
        // 所以两个类都要挂（只挂 Canvas 会 0 命中，已验证）。
        for (String canvasCls : new String[] { "android.graphics.RecordingCanvas",
                "android.graphics.Canvas" }) {
            try {
                Class<?> cv = XposedHelpers.findClass(canvasCls, lp.classLoader);
                XposedBridge.hookAllMethods(cv, "drawBitmap", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args.length == 0 || !(param.args[0] instanceof Bitmap)) return;
                            Bitmap b = (Bitmap) param.args[0];
                            if (b.getWidth() > 320 || b.getHeight() > 320) return;
                            if (b.getWidth() < 32) return;
                            if (DRAWPROBE.incrementAndGet() > 14) return;
                            StringBuilder sb = new StringBuilder("DRAW ");
                            sb.append(param.thisObject.getClass().getSimpleName()).append(' ');
                            sb.append(describe(b)).append(" stack:");
                            StackTraceElement[] st = new Throwable().getStackTrace();
                            for (int i = 0; i < st.length && i < 16; i++) {
                                String cn = st[i].getClassName();
                                if (cn.startsWith("de.robv") || cn.startsWith("java.lang.Throwable")
                                        || cn.startsWith("com.tb710")) continue;
                                sb.append(" | ").append(cn).append('.').append(st[i].getMethodName());
                            }
                            log(sb.toString());
                        } catch (Throwable ignored) { }
                    }
                });
                dbg("Canvas probe hooked on " + canvasCls);
            } catch (Throwable t) {
                dbg("Canvas probe failed on " + canvasCls + ": " + t);
            }
        }
        // 位图来源探针：磁盘缓存(BitmapFactory) / 缩放
        try {
            Class<?> bf = XposedHelpers.findClass("android.graphics.BitmapFactory", lp.classLoader);
            for (final String m : new String[] { "decodeFile", "decodeFileDescriptor" }) {
                XposedBridge.hookAllMethods(bf, m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (DRAWPROBE.incrementAndGet() > 30) return;
                            Object a0 = param.args.length > 0 ? param.args[0] : null;
                            log("BitmapFactory." + m + "(" + a0 + ") -> " + describe(param.getResult()));
                        } catch (Throwable ignored) { }
                    }
                });
            }
        } catch (Throwable t) {
            dbg("BitmapFactory probe failed: " + t);
        }
        try {
            Class<?> bm = XposedHelpers.findClass("android.graphics.Bitmap", lp.classLoader);
            XposedBridge.hookAllMethods(bm, "createScaledBitmap", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (DRAWPROBE.incrementAndGet() > 40) return;
                        log("createScaledBitmap -> " + describe(param.getResult())
                                + " from " + describe(param.args.length > 0 ? param.args[0] : null));
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable t) {
            dbg("createScaledBitmap probe failed: " + t);
        }
    }

    /** 遍历当前 Activity 的视图树，把 android:id/icon 那些 ImageView 的类、尺寸、Drawable/Bitmap 打出来 */
    private void dumpIconViews(android.app.Activity a, String when) {
        try {
            android.view.View root = a.getWindow().getDecorView();
            StringBuilder sb = new StringBuilder("VIEWS[").append(when).append(']');
            int[] found = new int[] { 0 };
            walkViews(root, sb, found, 0);
            log(sb.toString());
        } catch (Throwable t) {
            log("dumpIconViews failed: " + t);
        }
    }

    private void walkViews(android.view.View v, StringBuilder sb, int[] found, int depth) {
        if (v == null || found[0] > 8 || depth > 40) return;
        try {
            if (v instanceof android.widget.ImageView && found[0] < 8) {
                String id = "";
                try { id = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) { }
                boolean isIcon = "icon".equals(id) || "app_icon".equals(id)
                        || v.getId() == android.R.id.icon;
                if (isIcon) {
                    android.graphics.drawable.Drawable d =
                            ((android.widget.ImageView) v).getDrawable();
                    sb.append(" | id=").append(id)
                      .append(" cls=").append(v.getClass().getName())
                      .append(" viewSize=").append(v.getWidth()).append('x').append(v.getHeight())
                      .append(" drawable=").append(describe(d));
                    if (d instanceof android.graphics.drawable.BitmapDrawable) {
                        sb.append(" bmp=").append(describe(
                                ((android.graphics.drawable.BitmapDrawable) d).getBitmap()));
                    } else if (d instanceof android.graphics.drawable.LayerDrawable) {
                        android.graphics.drawable.LayerDrawable ld =
                                (android.graphics.drawable.LayerDrawable) d;
                        int n = ld.getNumberOfLayers();
                        sb.append(" layers=").append(n);
                        for (int i = 0; i < n && i < 4; i++) {
                            sb.append(" [").append(describe(ld.getDrawable(i))).append(']');
                        }
                    }
                    found[0]++;
                }
            }
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    walkViews(g.getChildAt(i), sb, found, depth + 1);
                }
            }
        } catch (Throwable ignored) { }
    }

    /** 只打「跟遮罩/圆角/重绘有关」的字段，避免 logcat 4000 字节截断丢信息 */
    private static String dumpKeyFields(Object obj) {
        StringBuilder sb = new StringBuilder("{");
        for (Class<?> k = obj.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                String n = f.getName().toLowerCase(Locale.US);
                if (!(n.contains("mask") || n.contains("rect") || n.contains("radius")
                        || n.contains("redraw") || n.contains("variable") || n.contains("content")
                        || n.contains("zoom") || n.contains("style") || n.contains("iconbg")
                        || n.contains("iconwidth") || n.contains("iconheight"))) continue;
                try {
                    f.setAccessible(true);
                    sb.append(f.getName()).append('=').append(describe(f.get(obj))).append("; ");
                } catch (Throwable t) {
                    sb.append(f.getName()).append("=ERR; ");
                }
            }
        }
        return sb.append('}').toString();
    }

    /** 反射调 getXxxMask/Rect/Radius/Redraw 这类无参方法，兼容字段被改名/内联的情况 */
    private static String dumpGetters(Object obj) {
        StringBuilder sb = new StringBuilder("{");
        int n = 0;
        for (Method m : obj.getClass().getDeclaredMethods()) {
            if (m.getParameterTypes().length != 0) continue;
            String name = m.getName();
            if (!name.startsWith("get")) continue;
            String low = name.toLowerCase(Locale.US);
            if (!(low.contains("mask") || low.contains("rect") || low.contains("radius")
                    || low.contains("redraw") || low.contains("content"))) continue;
            if (m.getReturnType() == void.class) continue;
            try {
                m.setAccessible(true);
                sb.append(name).append("()=").append(describe(m.invoke(obj))).append("; ");
                if (++n > 20) break;
            } catch (Throwable ignored) { }
        }
        return sb.append('}').toString();
    }

    /** 直接调一次 createIconBitmap，量它产出的位图四边 alpha（对照 UI 上实际那张） */
    private void probeCreateIconBitmap(android.content.Context ctx, Object mgr) {
        try {
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            String pkg = "com.android.settings";
            Drawable d = pm.getApplicationIcon(pkg);
            Method target = null;
            for (Method m : mgr.getClass().getDeclaredMethods()) {
                if (m.getName().equals("createIconBitmap") && m.getParameterTypes().length >= 2) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                log("PROBE createIconBitmap: no such method");
                return;
            }
            target.setAccessible(true);
            Class<?>[] pt = target.getParameterTypes();
            Object[] args = new Object[pt.length];
            for (int i = 0; i < pt.length; i++) {
                if (pt[i] == android.content.Context.class) args[i] = ctx;
                else if (pt[i] == Drawable.class) args[i] = d;
                else if (pt[i] == String.class) args[i] = pkg;
                else if (pt[i] == boolean.class) args[i] = Boolean.FALSE;
                else if (pt[i] == int.class) args[i] = 0;
            }
            Object r = target.invoke(mgr, args);
            log("PROBE createIconBitmap(" + pkg + ") -> " + describe(r)
                    + "  srcDrawable=" + describe(d));
        } catch (Throwable t) {
            log("PROBE createIconBitmap failed: " + t);
        }
    }

    /** 打印 VivoTheme 主题路径 + IconRedrawManger 单例状态（含全部字段） */
    private void dumpTheme(android.content.Context ctx, String when) {
        StringBuilder sb = new StringBuilder("DIAG[").append(when).append(']');
        try { sb.append(" uid=").append(android.os.Process.myUid()); } catch (Throwable ignored) { }
        try { sb.append(" pid=").append(android.os.Process.myPid()); } catch (Throwable ignored) { }
        try { sb.append(" src=").append(ctx.getApplicationInfo().sourceDir); } catch (Throwable ignored) { }

        // 1) VivoTheme.getThemePath()
        try {
            Class<?> vt = Class.forName("com.vivo.content.VivoTheme");
            Method target = null;
            for (Method m : vt.getDeclaredMethods()) {
                if (m.getName().equals("getThemePath")) { target = m; break; }
            }
            if (target == null) {
                sb.append(" themePath=MISSING");
            } else {
                target.setAccessible(true);
                Object[] args = new Object[target.getParameterTypes().length];
                for (int i = 0; i < args.length; i++) {
                    args[i] = target.getParameterTypes()[i] == android.content.Context.class ? ctx : null;
                }
                sb.append(" themePath=").append(String.valueOf(target.invoke(null, args)));
            }
        } catch (Throwable t) {
            sb.append(" themePath=ERR:").append(t);
        }

        // 2) IconRedrawManger.getInstance(ctx).initFailed() + 全部字段
        try {
            Class<?> c = Class.forName("com.vivo.content.IconRedrawManger");
            Object mgr = null;
            try {
                Method get = c.getDeclaredMethod("getInstance", android.content.Context.class);
                get.setAccessible(true);
                mgr = get.invoke(null, ctx);
            } catch (Throwable t) {
                sb.append(" getInstance=ERR:").append(t);
            }
            if (mgr != null) {
                try {
                    Method inf = c.getDeclaredMethod("initFailed");
                    inf.setAccessible(true);
                    sb.append(" initFailed=").append(inf.invoke(mgr));
                } catch (Throwable t) {
                    sb.append(" initFailed=ERR:").append(t);
                }
                log(sb.toString());
                log("DIAG_KEY " + dumpKeyFields(mgr));
                log("DIAG_GET " + dumpGetters(mgr));
                String all = dumpFields(mgr);
                for (int i = 0, chunk = 0; i < all.length(); i += 900, chunk++) {
                    log("DIAG_FIELDS#" + chunk + " "
                            + all.substring(i, Math.min(all.length(), i + 900)));
                }
                // 主动补一次 init(ctx)（cfg giconinit=1），看红绘输出是否变化
                if (cfgInt("giconinit", 0) && INITDONE.compareAndSet(false, true)) {
                    log("INIT before: " + dumpKeyFields(mgr));
                    try {
                        Method init = null;
                        for (Method m : mgr.getClass().getDeclaredMethods()) {
                            if (m.getName().equals("init") && m.getParameterTypes().length == 1
                                    && m.getParameterTypes()[0] == android.content.Context.class) {
                                init = m;
                                break;
                            }
                        }
                        if (init == null) {
                            log("INIT: no init(Context) method");
                        } else {
                            init.setAccessible(true);
                            init.invoke(mgr, ctx);
                            log("INIT called ok");
                        }
                    } catch (Throwable t) {
                        log("INIT failed: " + t);
                    }
                    log("INIT after: " + dumpKeyFields(mgr));
                    probeCreateIconBitmap(ctx, mgr);
                }
                return;
            }
        } catch (Throwable t) {
            sb.append(" IconRedrawManger=ERR:").append(t);
        }
        log(sb.toString());
    }

    private static String dumpFields(Object obj) {
        StringBuilder fs = new StringBuilder("{");
        for (Class<?> k = obj.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    String s;
                    if (v instanceof Bitmap) {
                        Bitmap b = (Bitmap) v;
                        s = "Bitmap[" + b.getWidth() + "x" + b.getHeight() + " cov=" + fmt(edgeAlpha(b)) + "]";
                    } else if (v instanceof Drawable) {
                        s = ((Drawable) v).getClass().getSimpleName();
                    } else {
                        s = String.valueOf(v);
                    }
                    if (s.length() > 100) s = s.substring(0, 100) + "...";
                    fs.append(k.getSimpleName()).append('.').append(f.getName()).append('=').append(s).append("; ");
                } catch (Throwable t) {
                    fs.append(f.getName()).append("=ERR; ");
                }
            }
        }
        return fs.append('}').toString();
    }

    /** 全量打点：把这些类声明的每个方法都挂上，打印入参/返回值（Bitmap 带尺寸与四边 alpha 覆盖率） */
    private void traceClass(ClassLoader cl, String clsName) {
        Class<?> c;
        try {
            c = XposedHelpers.findClass(clsName, cl);
        } catch (Throwable t) {
            dbg("trace " + clsName + " absent");
            return;
        }
        int n = 0;
        for (Method mm : c.getDeclaredMethods()) {
            if (mm.getName().equals("<clinit>")) continue;
            try {
                XposedBridge.hookMethod(mm, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (PATHCAP.incrementAndGet() > 160) return;
                            StringBuilder sb = new StringBuilder("path ");
                            sb.append(param.method.getDeclaringClass().getSimpleName())
                                    .append('.').append(param.method.getName()).append('(');
                            Object[] args = param.args;
                            if (args != null) {
                                for (int i = 0; i < args.length; i++) {
                                    if (i > 0) sb.append(',');
                                    Object a = args[i];
                                    if (a instanceof String) sb.append((String) a);
                                    else sb.append(describe(a));
                                }
                            }
                            sb.append(") -> ").append(describe(param.getResult()));
                            log(sb.toString());
                        } catch (Throwable ignored) { }
                    }
                });
                n++;
            } catch (Throwable ignored) { }
        }
        dbg("trace " + clsName + " methods=" + n);
    }

    private static Object getField(Object obj, String name) {
        if (obj == null) return null;
        for (Class<?> k = obj.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                java.lang.reflect.Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (Throwable ignored) { }
        }
        return null;
    }

    private static String describe(Object v) {
        if (v == null) return "null";
        try {
            if (v instanceof Bitmap) {
                Bitmap b = (Bitmap) v;
                return "Bitmap[" + b.getWidth() + "x" + b.getHeight() + " cov=" + fmt(edgeAlpha(b)) + "]";
            }
            if (v instanceof Drawable) {
                Drawable d = (Drawable) v;
                return "Drawable[" + d.getClass().getSimpleName() + " intr="
                        + d.getIntrinsicWidth() + "x" + d.getIntrinsicHeight() + " cov=" + fmt(cover(d)) + "]";
            }
        } catch (Throwable ignored) { }
        String s = String.valueOf(v);
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }

    /** 四边不透明像素占比（每边最多采 64 点）——判断图标是否「满版无留白」 */
    private static float edgeAlpha(Bitmap b) {
        try {
            int w = b.getWidth(), h = b.getHeight();
            int stepX = Math.max(1, w / 64), stepY = Math.max(1, h / 64);
            int hit = 0, total = 0;
            for (int x = 0; x < w; x += stepX) {
                if ((b.getPixel(x, 0) >>> 24) > 8) hit++;
                if ((b.getPixel(x, h - 1) >>> 24) > 8) hit++;
                total += 2;
            }
            for (int y = 0; y < h; y += stepY) {
                if ((b.getPixel(0, y) >>> 24) > 8) hit++;
                if ((b.getPixel(w - 1, y) >>> 24) > 8) hit++;
                total += 2;
            }
            return total == 0 ? -1f : (float) hit / total;
        } catch (Throwable t) {
            return -1f;
        }
    }

    // ═══════════ Toast 探针 ═══════════

    /** 排障用：证明模块确实注入到目标进程（日志被压时靠 Toast 看） */
    private void hookToast(final XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod("android.app.Activity", lp.classLoader, "onCreate",
                    android.os.Bundle.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                android.content.Context ctx = (android.content.Context) param.thisObject;
                                android.widget.Toast.makeText(ctx,
                                        "TB710 iconnorm: " + lp.packageName + " scale=" + cfg("giconscale"),
                                        android.widget.Toast.LENGTH_LONG).show();
                            } catch (Throwable ignored) { }
                        }
                    });
            log("toast probe installed pkg=" + lp.packageName);
        } catch (Throwable t) {
            log("hookToast failed: " + t);
        }
    }

    // ═══════════ hooks ═══════════

    private void hookLoaders(ClassLoader cl) {
        // 0) vivo 设置列表的图标控件（它自己重写/自绘，不走 ImageView.setImageDrawable）
        hookVivoIconView(cl, "com.vivo.settings.CommonImageView");
        hookVivoIconView(cl, "com.vivo.settings.view.CommonImageView");
        // 0b) 取图入口：com.vivo.settings.ListViewImageLoader#loadImageFromPkgName(Context,String) -> Bitmap
        hookBitmapLoader(cl, "com.vivo.settings.ListViewImageLoader",
                "loadImageFromPkgName", "loadBitmapFormContacts", "getDefaultItemBitmap");
        // 0c) vivo 最终的图标位图生成点
        hookBitmapLoader(cl, "com.vivo.content.IconRedrawManger", "createIconBitmap");

        // 1) PackageItemInfo.loadIcon(PM) / loadUnbadgedIcon(PM)
        try {
            Class<?> pii = XposedHelpers.findClass("android.content.pm.PackageItemInfo", cl);
            for (final String m : new String[] { "loadIcon", "loadUnbadgedIcon" }) {
                XposedBridge.hookAllMethods(pii, m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        wrap(param, "PII." + m);
                    }
                });
            }
        } catch (Throwable t) {
            log("hook PackageItemInfo failed: " + t);
        }

        // 2) vivo 把 IconDrawableFactory 挪到了 android.util
        for (String cls : new String[] { "android.util.IconDrawableFactory",
                "android.app.IconDrawableFactory" }) {
            try {
                Class<?> f = XposedHelpers.findClass(cls, cl);
                XposedBridge.hookAllMethods(f, "getBadgedIcon", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        wrap(param, "factory");
                    }
                });
            } catch (Throwable ignored) { }
        }

        // 3) 兜底：任何页面的图标最终都会进 ImageView
        hookImageView(cl);
    }

    private void hookImageView(ClassLoader cl) {
        Class<?> iv;
        try {
            iv = XposedHelpers.findClass("android.widget.ImageView", cl);
        } catch (Throwable t) {
            dbg("hookImageView: no ImageView " + t);
            return;
        }
        try {
            XposedBridge.hookAllMethods(iv, "setImageDrawable", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!cfgInt("giconiv", 1)) return;
                        Object a0 = param.args.length > 0 ? param.args[0] : null;
                        if (!(a0 instanceof Drawable)) return;
                        Drawable d = (Drawable) a0;
                        if (d instanceof Norm) return;
                        float scale = cfgFloat("giconscale", 0.85f);
                        float fullThr = cfgFloat("giconfull", 0.45f);
                        if (scale <= 0f || scale >= 1f) return;
                        float cv = cover(d);
                        dbg("IV.drawable " + d.getClass().getName() + " intr=" + d.getIntrinsicWidth()
                                + "x" + d.getIntrinsicHeight() + " cov=" + fmt(cv));
                        if (cv >= fullThr) {
                            param.args[0] = new Norm(d, scale);
                            dbg("IV.drawable WRAP -> " + scale);
                        }
                    } catch (Throwable t) {
                        dbg("IV.setImageDrawable failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            dbg("hook setImageDrawable failed: " + t);
        }
        try {
            XposedBridge.hookAllMethods(iv, "setImageBitmap", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!cfgInt("giconbmp", 1)) return;
                        Object a0 = param.args.length > 0 ? param.args[0] : null;
                        if (!(a0 instanceof Bitmap)) return;
                        Bitmap bm = (Bitmap) a0;
                        float scale = cfgFloat("giconscale", 0.85f);
                        float fullThr = cfgFloat("giconfull", 0.45f);
                        if (scale <= 0f || scale >= 1f) return;
                        float cv = edgeAlpha(bm);
                        dbg("IV.bitmap " + bm.getWidth() + "x" + bm.getHeight() + " cov=" + fmt(cv));
                        if (cv >= fullThr) {
                            param.args[0] = inset(bm, scale);
                            dbg("IV.bitmap INSET -> " + scale);
                        }
                    } catch (Throwable t) {
                        dbg("IV.setImageBitmap failed: " + t);
                    }
                }
            });
        } catch (Throwable t) {
            dbg("hook setImageBitmap failed: " + t);
        }
        dbg("hookImageView ok");
    }

    /** 挂「返回 Bitmap 的图标加载方法」：满版就返回一张内缩后的新 Bitmap（不影响布局尺寸） */
    private void hookBitmapLoader(ClassLoader cl, String clsName, final String... methods) {
        Class<?> c;
        try {
            c = XposedHelpers.findClass(clsName, cl);
        } catch (Throwable t) {
            dbg("loader " + clsName + " not present");
            return;
        }
        int n = 0;
        for (final String name : methods) {
            try {
                XposedBridge.hookAllMethods(c, name, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object r = param.getResult();
                            if (!(r instanceof Bitmap)) return;
                            if (!cfgInt("giconbmp", 1)) return;
                            float scale = cfgFloat("giconscale", 0.85f);
                            float fullThr = cfgFloat("giconfull", 0.45f);
                            if (scale <= 0f || scale >= 1f) return;
                            Bitmap bm = (Bitmap) r;
                            float cv = edgeAlpha(bm);
                            dbg("loader." + name + " " + describe(bm)
                                    + " arg=" + (param.args.length > 1 ? String.valueOf(param.args[1]) : "?"));
                            if (cv < fullThr) return;
                            param.setResult(inset(bm, scale));
                            dbg("loader." + name + " INSET -> " + scale);
                        } catch (Throwable t) {
                            dbg("loader." + name + " failed: " + t);
                        }
                    }
                });
                n++;
            } catch (Throwable t) {
                dbg("loader." + name + " hook failed: " + t);
            }
        }
        dbg("hookBitmapLoader " + clsName + " hooked=" + n);
    }

    /** 挂 vivo 自定义图标控件的「设置图片」方法：Drawable 包一层，Bitmap 直接内缩 */
    private void hookVivoIconView(ClassLoader cl, String clsName) {
        Class<?> c;
        try {
            c = XposedHelpers.findClass(clsName, cl);
        } catch (Throwable t) {
            dbg("CommonIV " + clsName + " not present");
            return;
        }
        int n = 0;
        try {
            for (Method mm : c.getDeclaredMethods()) {
                String name = mm.getName();
                if (!(name.startsWith("setImage") || name.equals("setIcon")
                        || name.equals("setDrawable") || name.equals("setSource"))) continue;
                Class<?>[] pt = mm.getParameterTypes();
                if (pt.length < 1) continue;
                if (pt[0] != Drawable.class && pt[0] != Bitmap.class) continue;
                XposedBridge.hookMethod(mm, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object a0 = param.args[0];
                            float scale = cfgFloat("giconscale", 0.85f);
                            float fullThr = cfgFloat("giconfull", 0.45f);
                            if (scale <= 0f || scale >= 1f) return;
                            if (a0 instanceof Drawable) {
                                Drawable d = (Drawable) a0;
                                if (d instanceof Norm) return;
                                float cv = cover(d);
                                dbg("CommonIV." + param.method.getName() + " " + describe(d));
                                if (cv >= fullThr) {
                                    param.args[0] = new Norm(d, scale);
                                    dbg("CommonIV WRAP -> " + scale);
                                }
                            } else if (a0 instanceof Bitmap) {
                                if (!cfgInt("giconbmp", 1)) return;
                                Bitmap bm = (Bitmap) a0;
                                float cv = edgeAlpha(bm);
                                dbg("CommonIV." + param.method.getName() + " " + describe(bm));
                                if (cv >= fullThr) {
                                    param.args[0] = inset(bm, scale);
                                    dbg("CommonIV INSET -> " + scale);
                                }
                            }
                        } catch (Throwable t) {
                            dbg("CommonIV hook failed: " + t);
                        }
                    }
                });
                n++;
            }
            dbg("hookVivoIconView " + clsName + " hooked=" + n);
        } catch (Throwable t) {
            dbg("hookVivoIconView " + clsName + " failed: " + t);
        }
    }

    /** 后置拦截：把 PackageManager 返回的 Drawable 结果换掉（默认关闭，见文件头说明） */
    private void wrap(XC_MethodHook.MethodHookParam param, String from) {
        try {
            Object r = param.getResult();
            if (!(r instanceof Drawable)) return;
            Drawable d = (Drawable) r;
            if (d instanceof Norm) return;
            float scale = cfgFloat("giconscale", 0.85f);
            float fullThr = cfgFloat("giconfull", 0.45f);
            if (scale <= 0f || scale >= 1f) return;
            float cv = cover(d);
            log(from + " " + describe(d));
            if (!cfgInt("giconpii", 0)) return;
            if (cv < fullThr) return;
            param.setResult(new Norm(d, scale));
            dbg(from + " WRAP -> " + scale);
        } catch (Throwable t) {
            dbg("wrap failed: " + t);
        }
    }

    // ═══════════ 满版判定 / 内缩 ═══════════

    /** 画进 40x40 量四边不透明占比；超过阈值 ⇒ 内容顶满（无留白） */
    private static float cover(Drawable d) {
        try {
            final int N = 40;
            Bitmap b = Bitmap.createBitmap(N, N, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            d.setBounds(0, 0, N, N);
            d.draw(c);
            int[] px = new int[N * N];
            b.getPixels(px, 0, N, 0, 0, N, N);
            b.recycle();
            int hit = 0;
            for (int i = 0; i < N; i++) {
                if ((px[i] >>> 24) > 8) hit++;
                if ((px[(N - 1) * N + i] >>> 24) > 8) hit++;
                if ((px[i * N] >>> 24) > 8) hit++;
                if ((px[i * N + N - 1] >>> 24) > 8) hit++;
            }
            return (float) hit / (4 * N);
        } catch (Throwable t) {
            return -1f;
        }
    }

    /** 内容等比内缩、画布尺寸不变的位图 */
    private static Bitmap inset(Bitmap src, float scale) {
        try {
            int w = src.getWidth(), h = src.getHeight();
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            int nw = Math.round(w * scale), nh = Math.round(h * scale);
            Rect dst = new Rect((w - nw) / 2, (h - nh) / 2, (w + nw) / 2, (h + nh) / 2);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(src, null, dst, p);
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    /** 等比例内缩的包装：类型退化成 Drawable，intrinsic 保持原值（不影响布局） */
    private static final class Norm extends Drawable implements Drawable.Callback {
        private final Drawable child;
        private final float scale;

        Norm(Drawable c, float s) {
            this.child = c;
            this.scale = s;
            try { c.setCallback(this); } catch (Throwable ignored) { }
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            int w = b.width(), h = b.height();
            int nw = Math.round(w * scale), nh = Math.round(h * scale);
            int l = b.left + (w - nw) / 2, t = b.top + (h - nh) / 2;
            child.setBounds(l, t, l + nw, t + nh);
            child.draw(canvas);
        }

        @Override public void setAlpha(int a) { child.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter cf) { child.setColorFilter(cf); }
        @Override public int getOpacity() { return child.getOpacity(); }
        @Override public int getIntrinsicWidth() { return child.getIntrinsicWidth(); }
        @Override public int getIntrinsicHeight() { return child.getIntrinsicHeight(); }
        @Override public boolean isStateful() { return child.isStateful(); }
        @Override protected boolean onStateChange(int[] st) { return child.setState(st); }

        @Override public void invalidateDrawable(Drawable who) { invalidateSelf(); }
        @Override public void scheduleDrawable(Drawable who, Runnable what, long when) { scheduleSelf(what, when); }
        @Override public void unscheduleDrawable(Drawable who, Runnable what) { unscheduleSelf(what); }
    }

    // ═══════════ cfg ═══════════

    private static String cfg(String key) {
        for (String p : CFG_PATHS) {
            String v = readKey(p, key);
            if (v != null) return v;
        }
        return null;
    }

    private static String readKey(String path, String key) {
        try {
            File f = new File(path);
            if (!f.exists()) return null;
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            try {
                byte[] buf = new byte[(int) Math.min(raf.length(), 8192)];
                raf.readFully(buf);
                String all = new String(buf, "UTF-8").replace("\uFEFF", "");
                for (String line : all.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    if (line.substring(0, eq).trim().equals(key)) return line.substring(eq + 1).trim();
                }
            } finally {
                raf.close();
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean cfgInt(String key, int def) {
        String v = cfg(key);
        if (v == null) return def != 0;
        try { return Integer.parseInt(v) != 0; } catch (Throwable t) { return def != 0; }
    }

    private static float cfgFloat(String key, float def) {
        String v = cfg(key);
        if (v == null) return def;
        try { return Float.parseFloat(v); } catch (Throwable t) { return def; }
    }

    private static String fmt(float f) {
        return String.format(Locale.US, "%.2f", f);
    }

    /** 每进程最多记 80 条，避免刷屏 */
    private static void dbg(String msg) {
        if (cfgInt("giconlog", 0) && LOGCAP.incrementAndGet() <= 80) log(msg);
    }

    private static void log(String msg) {
        try { android.util.Log.e("TB710ICON", TAG + " " + msg); } catch (Throwable ignored) { }
        try { XposedBridge.log(TAG + ": " + msg); } catch (Throwable ignored) { }
    }
}
