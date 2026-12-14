package com.tb710.fixall;

import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-20（logs\182 §5.9）：只做取证，不改行为。
 *
 * 背景：跨设备文件互访最后卡在 native vdfs 的 `checkFileOperatePermission` ——
 * 权限库 `/data/vdfs/FuseDataBase.db` 的 `file_permissions(userPkg, authorizerPkg, …)` 里没有任何登记，
 * 于是 `vdfsfuse` 对 OPEN/READ/WRITE 一律返回 EPERM。
 * 注册入口是 AIDL `com.vivo.cowork.file.IVDistributedFileManager.registerFileOperatePermission(...)`，
 * Java 侧封装在 `com.vivo.cowork.distributed.file.DistributedFileManager` /
 * `com.vivo.proxy.file.DdsFileManager`，由使用方 App 调用。
 *
 * 这里在 filemanager / gallery 进程里把这两个封装类上所有 register/unregister 方法都挂一遍，
 * 打出「调用没调用、参数是什么、返回什么、有没有抛异常」，用来判断到底是：
 *   a) 根本没调用 —— 需要在 App 层补一次登记；还是
 *   b) 调了但失败 —— 要看 native 的 `register fail, key=%s` 对应哪一步。
 */
public class VdfsPermProbe implements IXposedHookLoadPackage {

    private static final String TAG = "[VdfsPerm] ";
    private static final String[] CLIENT_PKGS = {
            "com.android.filemanager",
            "com.vivo.gallery",
            "com.vivo.vdfs"
    };
    private static final String[] TARGET_CLASSES = {
            "com.vivo.cowork.distributed.file.DistributedFileManager",
            "com.vivo.proxy.file.DdsFileManager"
    };

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!isClient(lp.packageName)) return;
        log("probe loaded pkg=" + lp.packageName + " proc=" + lp.processName);
        for (String name : TARGET_CLASSES) {
            try {
                Class<?> cls = XposedHelpers.findClass(name, lp.classLoader);
                hookAll(cls, "registerFileOperatePermission");
                hookAll(cls, "unRegisterFileOperatePermission");
                hookAll(cls, "checkFileOperatePermission");
                log("hooked " + name);
            } catch (Throwable t) {
                log("hook " + name + " skipped: " + t.getClass().getSimpleName());
            }
        }
    }

    private static boolean isClient(String pkg) {
        if (pkg == null) return false;
        for (String p : CLIENT_PKGS) if (p.equals(pkg)) return true;
        return false;
    }

    private static void hookAll(Class<?> cls, final String method) {
        try {
            XposedBridge.hookAllMethods(cls, method, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    log(method + " before args=" + dump(param.args));
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    log(method + " after result=" + param.getResult()
                            + " throwable=" + (param.getThrowable() == null ? "none"
                            : param.getThrowable().getClass().getSimpleName() + ":" + param.getThrowable().getMessage()));
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private static String dump(Object[] args) {
        if (args == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.length; i++) {
            if (i > 0) sb.append(", ");
            Object a = args[i];
            if (a == null) sb.append("null");
            else if (a instanceof String || a instanceof Number || a instanceof Boolean) sb.append(a);
            else sb.append(a.getClass().getSimpleName());
        }
        return sb.append(']').toString();
    }

    private static void log(String msg) {
        try {
            XposedBridge.log(TAG + msg);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("VdfsPermProbe", msg);
        } catch (Throwable ignored) {
        }
    }
}
