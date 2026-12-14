/*
 * ============================================================
 *  Cross-vendor ROM port fixes
 *  SPDX-License-Identifier: GPL-3.0-or-later
 *  License: GPLv3 + 禁止商业售卖/禁止加密闭源
 *  本项目完全免费，如果你花钱购买了此移植包，说明你被骗了！
 * ============================================================
 *
 * com.tb710.fixall.EnumRetryHook（2026-11-25 由 face 模块迁入）
 * 修「人脸模板重启后失效」：enumerateEnrollments -> []，但模板还在盘上。
 *
 * 实测病因（厂商 system + 另一厂商 vendor 的拼接 ROM）：
 *   开机早期 system_server 里的 FaceService/VivoFaceServiceImpl 建好虚拟 session 后立刻
 *   enumerateEnrollments；而 FaceHalBridge.engineEnumerate() 的 waitForEngine(3000) 只等 3 秒。
 *   此时此刻有两件事同时不成立：
 *     (1) PMS 还没把本模块（com.tb710.fixall）的组件表建完 ⇒ bind 直接失败
 *         W ActivityManager: Unable to start service Intent { xflg=0x4
 *           cmp=com.tb710.fixall/com.tb710.fixall.FaceEngineService } U=0: not found
 *     (2) 用户 0 还是 RUNNING_LOCKED，CE 没挂上 ⇒ /data/user/0/com.tb710.fixall/files/
 *         arcfaceid/feature_0 根本读不到。
 *   3 秒后 enumerateEnrollments -> []，框架/设置认为「未录入」；系统只在开机枚举这一次，
 *   之后不会自愈，于是看起来“模板丢了”。
 *   （已实测排除：组件缺失、包名/签名、direct-boot 标记 —— uid 0 的 am startservice 同时刻能起；
 *     framework 重启后 CE 已挂载，bind 依旧 not found，说明 bind 只是“太早”。）
 *
 * 做法（新增类；作者 dex 的方法体一个字节都不动）：
 *   1) 本类和作者入口类一起登记在 fixall 的 assets/xposed_init 里（两条独立入口），
 *      LSPosed 实例化本类时 <clinit> 就跑了 —— 合并前靠「改 superclass」达到同样效果，
 *      现在不需要再改 ClassDef，作者 dex 连 ClassDef 都不动；
 *   2) <clinit> 只起后台线程，线程里重试装 hook（<clinit> 阶段 Xposed 可能还没就绪）；
 *   3) 装两个 hook：
 *      a. FaceHalBridge$19$1.run()（enumerate 的 Runnable）：
 *         引擎还没 bind 或用户还没解锁时，先 setResult(null) 跳过，
 *         派线程等到「引擎可达 且 用户已解锁」后再调一次 run()（带重入保护），
 *         于是框架/客户端最终拿到的是真实模板 id 而不是假的空表；
 *      b. FaceHalBridge.engineEnumerate()（兜底）：进入前若引擎不可达就原地短重试。
 *   4) 预热线程：每 1s 调 waitForEngine(1500) 直到 bind 成功（引擎进程尽早起来）。
 *   5) 只在 system_server 里装（uid==1000），日志走 android.util.Log。
 *
 * 2026-11-25 合并：本类原属独立 LSP 模块 com.tb710.face（作者方案人脸桥），
 *   现合并进 com.tb710.fixall，目标是一个 LSP 模块 APK。
 *   作者那 51 个类按同名前缀整体迁到 com.tb710.fixall.*（dex 级重命名，方法体不变），
 *   引擎服务也从 com.tb710.face/com.tb710.aiofix.FaceEngineService 变成
 *   com.tb710.fixall/com.tb710.fixall.FaceEngineService，故下面 BRIDGE_CLS 等常量同步改。
 */
package com.tb710.fixall;

import android.content.Context;
import android.os.Process;
import android.os.UserManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;


import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class EnumRetryHook implements IXposedHookLoadPackage {

    private static final String TAG = "TB710EnumRetry";
    private static final String BRIDGE_CLS = "com.tb710.fixall.FaceHalBridge";
    private static final String ENUM_RUNNABLE_CLS = "com.tb710.fixall.FaceHalBridge$19$1";

    private static final long WAIT_MAX_MS = 600000L;   // 最长等 10 分钟（等用户解锁）
    private static final long WAIT_STEP_MS = 500L;
    private static final long BIND_WAIT_MS = 1500L;
    private static final long PREWARM_MAX_MS = 600000L;
    private static final long INSTALL_RETRY_MS = 60000L;

    private static volatile boolean sInstalled = false;
    private static volatile boolean sBooted = false;
    private static final ThreadLocal<Boolean> sInDeferred =
            new ThreadLocal<Boolean>() {
                @Override
                protected Boolean initialValue() {
                    return Boolean.FALSE;
                }
            };

    static {
        try {
            Log.i(TAG, "clinit: uid=" + Process.myUid());
            boot();
        } catch (Throwable th) {
            Log.e(TAG, "clinit err", th);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null) {
            return;
        }
        try {
            boot();
        } catch (Throwable th) {
            Log.e(TAG, "handleLoadPackage err", th);
        }
    }

    private static synchronized void boot() {
        if (sBooted) {
            return;
        }
        sBooted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                if (Process.myUid() == Process.SYSTEM_UID) {
                    bootSystemServer();
                }
            }
        }, "TB710EnumBoot");
        t.setDaemon(true);
        t.start();
    }

    /** :face 进程：引擎的模板目录改到 DE（device protected）存储，解锁后把 CE 老模板搬过去。 */
    private static void bootEngineProcess() {
        final ClassLoader cl = EnumRetryHook.class.getClassLoader();
        long start = System.currentTimeMillis();
        int tries = 0;
        while (System.currentTimeMillis() - start < INSTALL_RETRY_MS) {
            tries++;
            try {
                final Class<?> svc = XposedHelpers.findClassIfExists(
                        "com.tb710.fixall.FaceEngineService", cl);
                if (svc == null) {
                    sleepQuiet(250L);
                    continue;
                }
                Log.i(TAG + "De", "engine process uid=" + Process.myUid()
                        + ", hook FaceEngineService.onCreate");
                XposedBridge.hookAllMethods(svc, "onCreate", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        try {
                            applyDeviceProtectedDir(param.thisObject);
                        } catch (Throwable th) {
                            Log.e(TAG + "De", "applyDeviceProtectedDir err", th);
                        }
                    }
                });
                Log.i(TAG + "De", "onCreate hook installed after " + tries + " try");
                return;
            } catch (Throwable th) {
                if (tries == 1 || tries % 20 == 0) {
                    Log.w(TAG + "De", "engine hook try " + tries + " err: " + th);
                }
            }
            sleepQuiet(250L);
        }
        Log.e(TAG + "De", "engine hook FAILED after " + tries + " tries");
    }

    private static void applyDeviceProtectedDir(Object service) throws Throwable {
        Context ctx = (Context) service;
        Context de = ctx.createDeviceProtectedStorageContext();
        File deDir = new File(de.getFilesDir(), "arcfaceid");
        if (!deDir.exists()) {
            deDir.mkdirs();
        }
        XposedHelpers.setObjectField(service, "mFeatureDir", deDir.getAbsolutePath() + "/");
        Log.i(TAG + "De", "featureDir -> " + deDir.getAbsolutePath() + "/, deFiles=" + countFeatures(deDir));
        migrateWhenUnlocked(ctx, deDir);
    }

    /** CE 里的老模板，用户一解锁就搬到 DE，此后每次开机都不用再读 CE。 */
    private static void migrateWhenUnlocked(final Context ctx, final File deDir) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long start = System.currentTimeMillis();
                UserManager um = (UserManager) ctx.getSystemService(Context.USER_SERVICE);
                while (System.currentTimeMillis() - start < 900000L) {
                    boolean unlocked;
                    try {
                        unlocked = um != null && um.isUserUnlocked();
                    } catch (Throwable th) {
                        unlocked = false;
                    }
                    if (unlocked) {
                        try {
                            int n = copyMissing(new File(ctx.getFilesDir(), "arcfaceid"), deDir);
                            Log.i(TAG + "De", "migrate CE->DE done, copied=" + n
                                    + " deFiles=" + countFeatures(deDir));
                        } catch (Throwable th) {
                            Log.e(TAG + "De", "migrate err", th);
                        }
                        return;
                    }
                    sleepQuiet(2000L);
                }
            }
        }, "TB710EnumMigrate");
        t.setDaemon(true);
        t.start();
    }

    private static int copyMissing(File from, File to) {
        if (from == null || !from.isDirectory()) {
            return 0;
        }
        File[] files = from.listFiles();
        if (files == null) {
            return 0;
        }
        int n = 0;
        for (File f : files) {
            if (f == null || !f.isFile() || !f.getName().startsWith("feature_")) {
                continue;
            }
            File dst = new File(to, f.getName());
            if (dst.exists()) {
                continue;
            }
            try {
                FileInputStream in = new FileInputStream(f);
                try {
                    FileOutputStream out = new FileOutputStream(dst);
                    try {
                        byte[] buf = new byte[65536];
                        int r;
                        while ((r = in.read(buf)) > 0) {
                            out.write(buf, 0, r);
                        }
                        out.flush();
                    } finally {
                        out.close();
                    }
                } finally {
                    in.close();
                }
                n++;
                Log.i(TAG + "De", "migrated " + f.getName());
            } catch (Throwable th) {
                Log.e(TAG + "De", "copy " + f.getName() + " err", th);
            }
        }
        return n;
    }

    private static int countFeatures(File dir) {
        File[] f = dir.listFiles();
        return f == null ? 0 : f.length;
    }

    private static void bootSystemServer() {
                long start = System.currentTimeMillis();
                int tries = 0;
                while (!sInstalled && System.currentTimeMillis() - start < INSTALL_RETRY_MS) {
                    tries++;
                    try {
                        ClassLoader cl = EnumRetryHook.class.getClassLoader();
                        Class<?> bridge = XposedHelpers.findClassIfExists(BRIDGE_CLS, cl);
                        if (bridge != null) {
                            install(cl, bridge);
                            if (sInstalled) {
                                Log.i(TAG, "install ok after " + tries + " try ("
                                        + (System.currentTimeMillis() - start) + "ms)");
                                return;
                            }
                        } else if (tries == 1 || tries % 20 == 0) {
                            Log.w(TAG, "FaceHalBridge not found yet, try=" + tries);
                        }
                    } catch (Throwable th) {
                        if (tries == 1 || tries % 20 == 0) {
                            Log.w(TAG, "install try " + tries + " err: " + th);
                        }
                    }
                    sleepQuiet(250L);
                }
                if (!sInstalled) {
                    Log.e(TAG, "install FAILED after " + tries + " tries");
                }
    }

    private static synchronized void install(ClassLoader cl, final Class<?> bridge) {
        if (sInstalled) {
            return;
        }
        Log.i(TAG, "installing hooks on " + bridge.getName());

        // (a) enumerate 的 Runnable：等「引擎可达 + 用户已解锁」后再真跑
        Class<?> runnable = XposedHelpers.findClassIfExists(ENUM_RUNNABLE_CLS, cl);
        if (runnable == null && cl != null) {
            runnable = XposedHelpers.findClassIfExists(ENUM_RUNNABLE_CLS,
                    EnumRetryHook.class.getClassLoader());
        }
        if (runnable != null) {
            XposedBridge.hookAllMethods(runnable, "run", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (Boolean.TRUE.equals(sInDeferred.get())) {
                        return;   // 我们自己的重跑，放行
                    }
                    if (engineReady(bridge) && userUnlocked(bridge)) {
                        return;   // 条件都满足，直接原样跑
                    }
                    final Object self = param.thisObject;
                    param.setResult(null);   // 本轮先不跑（避免把 [] 发给客户端）
                    Log.i(TAG, "enumerate deferred: engineReady=" + engineReady(bridge)
                            + " userUnlocked=" + userUnlocked(bridge));
                    Thread t = new Thread(new Runnable() {
                        @Override
                        public void run() {
                            if (!waitUntilReady(bridge)) {
                                Log.w(TAG, "deferred: give up waiting, running anyway");
                            }
                            sInDeferred.set(Boolean.TRUE);
                            try {
                                XposedHelpers.callMethod(self, "run");
                                Log.i(TAG, "deferred: re-ran enumerate runnable");
                            } catch (Throwable th) {
                                Log.e(TAG, "deferred re-run err", th);
                            } finally {
                                sInDeferred.set(Boolean.FALSE);
                            }
                        }
                    }, "TB710EnumDefer");
                    t.setDaemon(true);
                    t.start();
                }
            });
            Log.i(TAG, "hooked " + ENUM_RUNNABLE_CLS + ".run");
        } else {
            Log.w(TAG, ENUM_RUNNABLE_CLS + " not found, only engineEnumerate hook");
        }

        // (b) 兜底：engineEnumerate 进入前短重试 bind
        XposedBridge.hookAllMethods(bridge, "engineEnumerate", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                if (engineReady(bridge)) {
                    return;
                }
                for (int i = 0; i < 3; i++) {
                    if (waitForEngine(bridge) != null) {
                        return;
                    }
                    sleepQuiet(300L);
                }
            }
        });
        Log.i(TAG, "hooked " + BRIDGE_CLS + ".engineEnumerate");

        sInstalled = true;
        startPrewarm(bridge);
    }

    /** 预热：引擎进程尽早起来（bind 成功即可，与 CE 是否解锁无关）。 */
    private static void startPrewarm(final Class<?> bridge) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long start = System.currentTimeMillis();
                int tries = 0;
                long nullCtxSince = -1;
                while (System.currentTimeMillis() - start < PREWARM_MAX_MS) {
                    tries++;
                    if (waitForEngine(bridge) != null) {
                        Log.i(TAG, "prewarm: engine bound after " + tries + " try, "
                                + (System.currentTimeMillis() - start) + "ms");
                        return;
                    }
                    // 不是 system_server 的 zygote 子进程（同样 uid 1000）里 sContext 永远为 null，
                    // 等 15 秒还没有就退出，别刷日志
                    if (!hasContext(bridge)) {
                        if (nullCtxSince < 0) {
                            nullCtxSince = System.currentTimeMillis();
                        } else if (System.currentTimeMillis() - nullCtxSince > 15000L) {
                            Log.i(TAG, "prewarm: no sContext in this process, stop");
                            return;
                        }
                    } else {
                        nullCtxSince = -1;
                    }
                    sleepQuiet(1000L);
                }
                Log.w(TAG, "prewarm: give up after " + tries + " tries");
            }
        }, "TB710EnumPrewarm");
        t.setDaemon(true);
        t.start();
    }

    private static boolean waitUntilReady(Class<?> bridge) {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < WAIT_MAX_MS) {
            if (engineReady(bridge) && userUnlocked(bridge)) {
                Log.i(TAG, "ready after " + (System.currentTimeMillis() - start) + "ms");
                return true;
            }
            // 用户解锁后 CE 才挂上；这里顺便把引擎 bind 起来
            if (!engineReady(bridge)) {
                waitForEngine(bridge);
            }
            sleepQuiet(WAIT_STEP_MS);
        }
        return false;
    }

    private static boolean hasContext(Class<?> bridge) {
        try {
            return XposedHelpers.getStaticObjectField(bridge, "sContext") != null;
        } catch (Throwable th) {
            return false;
        }
    }
    private static Object waitForEngine(Class<?> bridge) {
        try {
            return XposedHelpers.callStaticMethod(bridge, "waitForEngine",
                    Long.valueOf(BIND_WAIT_MS));
        } catch (Throwable th) {
            return null;
        }
    }

    private static boolean engineReady(Class<?> bridge) {
        try {
            Object binder = XposedHelpers.getStaticObjectField(bridge, "sEngineBinder");
            if (binder == null) {
                return false;
            }
            // 引擎进程可能被 LMK 杀掉：字段非空不代表 binder 还活着
            return ((android.os.IBinder) binder).isBinderAlive();
        } catch (Throwable th) {
            return false;
        }
    }

    private static boolean userUnlocked(Class<?> bridge) {
        try {
            Object ctx = XposedHelpers.getStaticObjectField(bridge, "sContext");
            if (!(ctx instanceof Context)) {
                return false;
            }
            UserManager um = (UserManager) ((Context) ctx).getSystemService(Context.USER_SERVICE);
            if (um == null) {
                return false;
            }
            if (um.isUserUnlocked()) {
                return true;
            }
            return false;
        } catch (Throwable th) {
            // 拿不到就按“已解锁”处理，别把用户卡死
            return false;
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
