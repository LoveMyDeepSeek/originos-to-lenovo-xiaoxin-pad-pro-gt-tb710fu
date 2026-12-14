package com.tb710.fixall;

import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-21：本机 framework 的 face 服务里有 vivo 的 HIDL 分支，
 *   com.android.server.biometrics.sensors.face.hidl.FaceUpdateActiveUserClient
 * 之类操作会去连 vendor.vivo.hardware.biometrics.face@2.0（本机不存在），
 * 永远完不成，把 BiometricScheduler 的队头堵死。
 *
 * 本 hook 在 system_server 里把 face.hidl.* 的操作直接丢弃（不调度），
 * 并对已就绪的 AIDL 路径放行；另附一条入队状态诊断日志（enqueue-state）。
 */
public class FaceHidlBypass implements IXposedHookLoadPackage {

    private static final String TAG = "[FaceHidl] ";
    private static final String SKIP_PREFIX = "com.android.server.biometrics.sensors.face.hidl.";

    /** 每个客户端类只打一次入队调用栈，避免队列被反复填充时刷爆 logcat。 */
    private static final java.util.Set<String> STACKED = java.util.Collections.synchronizedSet(
            new java.util.HashSet<String>());

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!"android".equals(lp.packageName)) return;

        try {
            final Class<?> scheduler = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.BiometricScheduler", lp.classLoader);
            XposedBridge.hookAllMethods(scheduler, "scheduleClientMonitor", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    try {
                        Object arg = (p.args != null && p.args.length > 0) ? p.args[0] : null;
                        if (arg == null) return;
                        String cn = arg.getClass().getName();
                        if (STACKED.add(cn)) {
                            log("ENQUEUE " + cn + "\nSTACK " + stack());
                        }
                        if (cn.startsWith(SKIP_PREFIX)) {
                            log("drop " + cn);
                            p.setResult(null);
                        }
                    } catch (Throwable t) {
                        log("schedule hook body: " + t);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    dump(scheduler, p.thisObject, "enqueue-state");
                }
            });
            log("BiometricScheduler.scheduleClientMonitor hook installed");

            // mVivoFaceService=null 是队列不肯启动的原因：vivo 的 scheduler 要等 VivoFaceServiceImpl 就位。
            // 这里用动态代理顶上，让 startNextOperationIfIdle 的前置条件成立。
            final Class<?> vivoIface = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.face.IVivoFaceService", lp.classLoader);
            final Object vivoProxy = java.lang.reflect.Proxy.newProxyInstance(
                    vivoIface.getClassLoader(), new Class<?>[]{vivoIface},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, java.lang.reflect.Method m, Object[] a) {
                            String mn = m.getName();
                            if ("toString".equals(mn)) return "vivoFaceServiceProxy";
                            if ("hashCode".equals(mn)) return System.identityHashCode(p);
                            if ("equals".equals(mn)) return p == (a != null && a.length > 0 ? a[0] : null);
                            log("vivoFaceService." + mn);
                            Class<?> r = m.getReturnType();
                            if (r == boolean.class) return Boolean.FALSE;
                            if (r == int.class) return 0;
                            if (r == long.class) return 0L;
                            if (r == void.class) return null;
                            return null;
                        }
                    });
            XposedBridge.hookAllConstructors(scheduler, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        for (java.lang.reflect.Field f : scheduler.getDeclaredFields()) {
                            if (f.getType() == vivoIface) {
                                f.setAccessible(true);
                                f.set(p.thisObject, vivoProxy);
                                log("set " + f.getName() + " = proxy");
                            }
                            // mCurrentUserRetriever 是 face.hidl 的 Supplier，HIDL 缺失时永远返回 USER_NONE，
                            // 于是队列永远在“等用户切换”。这里直接给它一个恒返回 0 的 Supplier。
                            if (f.getType() == java.util.function.Supplier.class) {
                                f.setAccessible(true);
                                Object sup = java.lang.reflect.Proxy.newProxyInstance(
                                        java.util.function.Supplier.class.getClassLoader(),
                                        new Class<?>[]{java.util.function.Supplier.class},
                                        new java.lang.reflect.InvocationHandler() {
                                            @Override
                                            public Object invoke(Object o, java.lang.reflect.Method m, Object[] a) {
                                                // toString/dataSize 之类被 Xposed 当成 String 用时不能返回 Integer，
                                                // 否则 "Couldn't convert result of type java.lang.Integer" 让整条 dump 失败。
                                                if ("toString".equals(m.getName())) return "supplier(0)";
                                                log("currentUserRetriever." + m.getName() + " -> 0");
                                                return Integer.valueOf(0);
                                            }
                                        });
                                f.set(p.thisObject, sup);
                                log("set " + f.getName() + " = supplier(0)");
                            }
                        }
                    } catch (Throwable t) {
                        log("set fields failed: " + t);
                    }
                }
            });
            log("vivoFaceService proxy installed");

            // mUserSwitchProvider == null 时，checkCurrentUserAndStartNextOperation 只会打
            // "Cannot start next operation." 然后直接 return，队列永远不启动。
            // 当前用户与目标用户都是 0，这里代为调用 startNextOperationIfIdle()。
            XposedBridge.hookAllMethods(scheduler, "checkCurrentUserAndStartNextOperation",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            try {
                                Object cur = XposedHelpers.getObjectField(p.thisObject, "mCurrentOperation");
                                Object pending = XposedHelpers.getObjectField(p.thisObject, "mPendingOperations");
                                int size = ((java.util.Collection<?>) pending).size();
                                if (cur == null && size > 0) {
                                    log("forcing startNextOperationIfIdle (pending=" + size + ")");
                                    XposedHelpers.callMethod(p.thisObject, "startNextOperationIfIdle");
                                }
                            } catch (Throwable t) {
                                log("force start failed: " + t);
                            }
                        }
                    });
            log("checkCurrentUser hook installed");

            // ---- 第 1 步取证：找出真正做门禁的方法，别再靠猜方法名 ----
            // (a) 把 BiometricScheduler 的全部方法签名打出来（vivo 可能改名/新增）
            try {
                StringBuilder sb = new StringBuilder("BiometricScheduler methods:");
                for (java.lang.reflect.Method m : scheduler.getDeclaredMethods()) {
                    sb.append("\n    ").append(m.getName()).append('(');
                    Class<?>[] ps = m.getParameterTypes();
                    for (int i = 0; i < ps.length; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(ps[i].getSimpleName());
                    }
                    sb.append(')');
                }
                log(sb.toString());
            } catch (Throwable t) {
                log("list methods failed: " + t);
            }

            // (b) 两个候选方法是"进入/退出 + 调用栈"，一次就能判定它们到底有没有被调用
            traceMethod(scheduler, "checkCurrentUserAndStartNextOperation");
            traceMethod(scheduler, "startNextOperationIfIdle");

            // (c) 最可靠的定位：谁在打 "Cannot start next operation." —— 抓 Slog.e 的调用栈
            try {
                Class<?> slog = XposedHelpers.findClass("android.util.Slog", lp.classLoader);
                XposedBridge.hookAllMethods(slog, "e", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            if (p.args == null || p.args.length < 2) return;
                            if (!"BiometricScheduler".equals(String.valueOf(p.args[0]))) return;
                            String msg = String.valueOf(p.args[1]);
                            if (msg.indexOf("next operation") < 0
                                    && msg.indexOf("Unable To Start") < 0) return;
                            log("SLOG-E " + msg + "\nSTACK " + stack());
                        } catch (Throwable t) {
                            log("slog hook body: " + t);
                        }
                    }
                });
                log("Slog.e gate tracer installed");
            } catch (Throwable t) {
                log("slog hook failed: " + t);
            }
        } catch (Throwable t) {
            log("hook failed: " + t);
        }
    }

    private static void traceMethod(Class<?> cls, String name) {
        try {
            XposedBridge.hookAllMethods(cls, name, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("ENTER " + name + "\nSTACK " + stack());
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    log("EXIT " + name + " result=" + String.valueOf(p.getResult())
                            + (p.hasThrowable() ? " throw=" + p.getThrowable() : ""));
                }
            });
            log("trace installed: " + name);
        } catch (Throwable t) {
            log("trace " + name + " failed: " + t);
        }
    }

    /** 去掉 Xposed 自身的框架帧，只留业务调用链。 */
    private static String stack() {
        StringBuilder sb = new StringBuilder();
        try {
            int n = 0;
            for (StackTraceElement e : new Throwable().getStackTrace()) {
                String s = e.toString();
                if (s.startsWith("de.robv.android.xposed")) continue;
                if (s.startsWith("java.lang.reflect.")) continue;
                if (s.startsWith("com.tb710.fixall.")) continue;
                sb.append("\n    at ").append(s);
                if (++n >= 20) break;
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static void dump(Class<?> cls, Object target, String tag) {
        try {
            StringBuilder sb = new StringBuilder(tag).append(':');
            for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                Object v;
                try {
                    v = f.get(target);
                } catch (Throwable t) {
                    v = "<" + t.getClass().getSimpleName() + ">";
                }
                String s = String.valueOf(v);
                if (s == null) s = "null";
                if (s.length() > 48) s = s.substring(0, 48);
                sb.append(' ').append(f.getName()).append('=').append(s);
            }
            log(sb.toString());
        } catch (Throwable t) {
            log(tag + " dump failed: " + t);
        }
    }

    /**
     * system_server 的 hook 在 logd 就绪前就跑完了，Log.i 全部丢失（本次实测：forceland 靠写文件才有记录）。
     * 所以这里除了 logcat 之外，再追加一份到 /data/system/facehidl_probe.log（system 可写）。
     */
    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("FaceHidl", s);
        } catch (Throwable ignored) {
        }
        try {
            java.io.File f = new java.io.File("/data/system/facehidl_probe.log");
            if (f.length() > 4 * 1024 * 1024) {
                // 超 4 MB 直接重建，别让 /data 被日志吃掉
                f.delete();
            }
            java.io.FileWriter w = new java.io.FileWriter(f, true);
            try {
                w.write(String.valueOf(System.currentTimeMillis()));
                w.write(' ');
                w.write(s);
                w.write('\n');
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }
}
