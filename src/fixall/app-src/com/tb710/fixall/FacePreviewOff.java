package com.tb710.fixall;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-22 M4：设置页的「面部录入预览」和 ArcSoft HAL 抢同一台相机。
 *
 * 现场证据（dumpsys media.camera，logs\206 §7）：
 *   Active Camera Clients: (Camera ID: 1, PID: 19814, Client Package Name: com.android.settings, state: 2)
 *   REJECT device 1 client for client.pid<5320>(=face HAL): "Higher-priority client using camera"
 * 即：设置页的 FaceEnrollPreviewFragment 自己开了相机（本该通过 HAL 的共享内存读预览，
 * 但本机 `FaceSharedMemory: NoSuchMethodException: SharedMemory.<init>[FileDescriptor]` 失效），
 * 于是 HAL 的 tryStartCamera 永远失败（status -10010），录入拿不到帧。
 *
 * 这里在 com.android.settings 进程里把预览片段的「开相机/启动」类方法短路掉（不执行、返回 null），
 * 让相机只归 HAL。副作用：录入页的预览画面会是空的（可接受；HAL 自己取流做算法）。
 * 回滚：从 assets/xposed_init 去掉本类。
 */
public class FacePreviewOff implements IXposedHookLoadPackage {

    private static final String TAG = "FacePreviewOff";
    private static final String TARGET_PKG = "com.android.settings";
    private static final String[] CLASSES = {
            "com.android.settings.biometrics.face.FaceEnrollPreviewFragment",
            "com.android.settings.biometrics.face.FaceSharedMemory"
    };
    /** 只短路"会去占相机"的方法；其它（布局/回调）不动。 */
    private static final String NAME_RE = "(?i).*(camera|open|start|bind|init|acquire).*";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) return;
        for (final String cn : CLASSES) {
            Class<?> c;
            try {
                c = XposedHelpers.findClass(cn, lp.classLoader);
            } catch (Throwable t) {
                log("class not found: " + cn);
                continue;
            }
            int n = 0;
            for (final Method m : c.getDeclaredMethods()) {
                final String name = m.getName();
                if (name.startsWith("$") || name.startsWith("lambda$") || name.startsWith("-$$")) continue;
                boolean hit = name.matches(NAME_RE);
                if (!hit) continue;
                try {
                    XposedBridge.hookAllMethods(c, name, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            log("skip " + c.getSimpleName() + "." + name + " (preview camera blocked)");
                            if (!void.class.equals(m.getReturnType())) {
                                p.setResult(null);
                            }
                        }
                    });
                    n++;
                } catch (Throwable t) {
                    log("hook " + name + " failed: " + t);
                }
            }
            log("installed on " + c.getSimpleName() + ": " + n + " methods");
        }

        // 2026-11-22：上面只拦到 writeCameraData（后处理），设置页仍然自己开了相机
        // （dumpsys media.camera 显示 camera 1 的 owner 一直是 com.android.settings）。
        // 这里直接把设置进程里的 CameraManager.openCamera 全部短路：设置页本来就不该占相机
        // —— 预览应由 HAL 通过共享内存提供（本机共享内存反射坏了）。副作用：录入页预览空白。
        try {
            Class<?> cm = XposedHelpers.findClass("android.hardware.camera2.CameraManager", lp.classLoader);
            XposedBridge.hookAllMethods(cm, "openCamera", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    log("blocked CameraManager.openCamera(" + (p.args != null && p.args.length > 0 ? p.args[0] : "?") + ")");
                    p.setResult(null);
                }
            });
            log("openCamera blocked in settings process");
        } catch (Throwable t) {
            log("openCamera hook failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log("[" + TAG + "] " + s);
        } catch (Throwable ignored) {
        }
    }
}
