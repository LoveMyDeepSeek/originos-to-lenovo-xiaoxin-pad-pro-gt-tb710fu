package com.tb710.fixall;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 合并自 LSPosed 模块 com.vivo.multifreeform（"前台多小窗 1.0"，第三方作者，无源码）。
 *
 * 原包 com.vivomultiwindow.Hook 的 classes.dex 只有这一个方法（dexdump 逐指令读出来的）：
 *   if (!"android".equals(lp.processName)) return;
 *   Class c = XposedHelpers.findClass("com.android.server.wm.VivoFreeformTaskController", lp.classLoader);
 *   XposedBridge.hookAllMethods(c, "getVivoFreeformTasksMaxShowNum",
 *       XC_MethodReplacement.returnConstant(6));
 *   整个方法体包在 try/catch(Throwable) 里（异常静默）。
 *
 * 这里逐条对齐：同样的进程判断（只看 system_server 的 processName == "android"）、同样的
 * 目标类/方法、同样恒返回 6、同样吞异常；只多打一行日志，便于 LSPosed 命中统计归因。
 */
public class MultiFreeformFix implements IXposedHookLoadPackage {

    private static final String TAG = "fixall[multifreeform]";
    private static final String PROC_SYSTEM_SERVER = "android";
    private static final String CLS_CONTROLLER = "com.android.server.wm.VivoFreeformTaskController";
    private static final String M_MAX_SHOW_NUM = "getVivoFreeformTasksMaxShowNum";
    /** vivo 默认 2，这里放开到 6（原模块行为） */
    private static final int MAX_SHOW_NUM = 6;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp == null || !PROC_SYSTEM_SERVER.equals(lp.processName)) {
                return;
            }
            Class<?> controller = XposedHelpers.findClass(CLS_CONTROLLER, lp.classLoader);
            XposedBridge.hookAllMethods(controller, M_MAX_SHOW_NUM,
                    XC_MethodReplacement.returnConstant(Integer.valueOf(MAX_SHOW_NUM)));
            log("hooked " + M_MAX_SHOW_NUM + " -> " + MAX_SHOW_NUM);
        } catch (Throwable t) {
            log("hook failed: " + t);
        }
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
    }
}
