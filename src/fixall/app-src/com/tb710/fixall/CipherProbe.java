package com.tb710.fixall;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-20（logs\185 §5）：只取证，不改行为。
 *
 * 背景：跨设备文件互访最后的失败是
 *   `[vConn_1005ConnBaseCipherNodeTAG] getSession failed: SecurityKeyException: err=189. os is not support DL`
 * 追下来是 `com.vivo.handoff.core.ld.a#l()` 里调用 `com.vivo.handoff.core.md.a#c(nodeId)` 拿状态：
 *   c.a==0 → 正常；c.a==-201/-22 → 明确"不支持 DL"；其它 → d 停 -1 → 抛 189。
 * `md.a#c` 又走 `com.vivo.seckeysdk.platform.utils.SecurityKeyProxy#m(...)`，
 * 后者是**反射调用** `com.vivo.services.cipher.utils.SecurityKeyProxy#vivoSecurityKeyOperate(...)`：
 *   构造时 `this.c = g.b("com.vivo.services.cipher.utils.SecurityKeyProxy")`，取不到就是 null，
 *   之后 `m()` 的反射调用返回 null → 包成 VivoSecurityKeyResult(-1000)。
 *
 * 本探针打三件事：
 *   1) SecurityKeyProxy 实例的 `c` 字段是不是 null（即平台类能否反射到）；
 *   2) 每次 `m(...)` 返回的 resultCode（字段 a）与数据的长度；
 *   3) `com.vivo.handoff.core.md.a#c(String)` 的最终返回值 a/b。
 */
public class CipherProbe implements IXposedHookLoadPackage {

    private static final String TAG = "[CipherProbe] ";
    private static final String PKG_CONNBASE = "com.vivo.connbase";

    private static final String CLS_PROXY = "com.vivo.seckeysdk.platform.utils.SecurityKeyProxy";
    private static final String CLS_RESULT = "com.vivo.seckeysdk.platform.utils.VivoSecurityKeyResult";
    private static final String CLS_MD_A = "com.vivo.handoff.core.md.a";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG_CONNBASE.equals(lp.packageName)) return;
        log("probe loaded pkg=" + lp.packageName + " proc=" + lp.processName);

        try {
            Class<?> proxy = XposedHelpers.findClass(CLS_PROXY, lp.classLoader);
            log("found " + CLS_PROXY);
            hookCtor(proxy);
            hookResultMethods(proxy);
        } catch (Throwable t) {
            log("proxy hook failed: " + t);
        }

        try {
            Class<?> mdA = XposedHelpers.findClass(CLS_MD_A, lp.classLoader);
            XposedBridge.hookAllMethods(mdA, "c", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    log("md.a#c(" + abbr(param.args) + ") -> " + describe(param.getResult())
                            + (param.getThrowable() == null ? "" : " throwable=" + param.getThrowable()));
                }
            });
            log("hooked " + CLS_MD_A + "#c");
        } catch (Throwable t) {
            log("md.a hook failed: " + t);
        }
    }

    /** 构造后读一次 `c` 字段：null 表示平台类反射不到。 */
    private static void hookCtor(Class<?> proxy) {
        try {
            XposedBridge.hookAllConstructors(proxy, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object self = param.thisObject;
                    Object platform = null;
                    try {
                        Field f = XposedHelpers.findField(self.getClass(), "c");
                        platform = f.get(self);
                    } catch (Throwable ignored) {
                    }
                    log("SecurityKeyProxy init: platform=" + (platform == null
                            ? "NULL  <= 反射不到 com.vivo.services.cipher.utils.SecurityKeyProxy"
                            : platform.getClass().getName()));
                }
            });
        } catch (Throwable t) {
            log("ctor hook failed: " + t);
        }
    }

    /** m(int,int,int,int,String,int,String,String,byte[]) 是所有加密操作的统一出口。 */
    private static void hookResultMethods(Class<?> proxy) {
        for (Method m : proxy.getDeclaredMethods()) {
            final String name = m.getName();
            if (!"m".equals(name) && !"q".equals(name)) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        log(name + "(" + abbr(param.args) + ") -> " + describe(param.getResult())
                                + (param.getThrowable() == null ? "" : " throwable=" + param.getThrowable()));
                    }
                });
                log("hooked " + name + "/" + m.getParameterTypes().length + " args");
            } catch (Throwable t) {
                log("hook " + name + " failed: " + t);
            }
        }
    }

    private static String describe(Object o) {
        if (o == null) return "null";
        try {
            Class<?> rc = Class.forName(CLS_RESULT);
            if (rc.isInstance(o)) {
                Object code = XposedHelpers.getObjectField(o, "a");
                Object data = XposedHelpers.getObjectField(o, "b");
                int len = data instanceof byte[] ? ((byte[]) data).length : -1;
                return "result{a=" + code + ", dataLen=" + len + "}";
            }
        } catch (Throwable ignored) {
        }
        if (o instanceof byte[]) return "byte[" + ((byte[]) o).length + "]";
        if (o instanceof String) return "str(" + ((String) o).length() + ")";
        return o.getClass().getSimpleName();
    }

    private static String abbr(Object[] args) {
        if (args == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(',');
            Object a = args[i];
            if (a == null) sb.append("null");
            else if (a instanceof Number || a instanceof Boolean) sb.append(a);
            else if (a instanceof String) sb.append('s').append(((String) a).length());
            else if (a instanceof byte[]) sb.append("b").append(((byte[]) a).length);
            else sb.append(a.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(TAG + msg);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("CipherProbe", msg);
        } catch (Throwable ignored) {
        }
    }
}
