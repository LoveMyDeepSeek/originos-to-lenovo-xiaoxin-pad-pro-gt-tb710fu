package com.tb710.fixall;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-22 M4（按 GPT 交接结论重写）：只做**只读探针**，不再强开按钮。
 *
 * 原来这里是把文案含「同意」的 TextView 强制 enabled=true。但 GPT 从镜像里的
 * FaceEnrollIntroduction 反汇编确认：那个按钮的 enabled 状态是由
 *   onCreate → setEnabled(false) → FaceManager.generateChallenge(cb)
 *   → cb 里 requestGatekeeperHat(challenge) → 拿到 69B HAT → setEnabled(true)
 * 这条链决定的。所以按钮被禁用 = **challenge 回调没回来 / HAT 拿不到**，
 * 而我们这边最可能的原因是 `ISession.generateChallenge()` 抛 DeadObjectException
 * （旧会话被按 userId 缓存、HAL 重启后 binder 已死，见 progt\m4\m1\m1_win0.txt:64,143）。
 * 强开按钮只会带着 null token 往下走；正确做法是让桥接交出**活着**的会话
 * （已由 FaceHidlProxy 的 cap* 钩子修），这里只把 HAT 结果打出来做判据。
 */
public class FaceConsentUnlock implements IXposedHookLoadPackage {

    private static final String TAG = "FaceHat";
    private static final String TARGET_PKG = "com.android.settings";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName)) return;
        try {
            Class<?> intro = XposedHelpers.findClass(
                    "com.android.settings.biometrics.face.FaceEnrollIntroduction", lp.classLoader);
            XposedBridge.hookAllMethods(intro, "requestGatekeeperHat", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    byte[] hat = (byte[]) p.getResult();
                    String s = "[FaceHat] len=" + (hat == null ? -1 : hat.length);
                    if (p.hasThrowable()) s += " error=" + p.getThrowable();
                    log(s);
                }
            });
            // challenge 侧：generateChallenge 的异常/回调也是同一链条上的判据
            try {
                Class<?> fm = XposedHelpers.findClass("android.hardware.face.FaceManager", lp.classLoader);
                XposedBridge.hookAllMethods(fm, "generateChallenge", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        log("[FaceHat] generateChallenge called");
                    }
                });
            } catch (Throwable ignored) {
            }
            log("HAT probe installed");
            // 2026-11-22：录入请求在建 client 之前就消失了（dumpsys face 的 Total Attempts 恒 0），
            // 所以要在 Settings 侧把「到底有没有调 FaceManager.enroll / generateChallenge / 结果如何」照亮。
            try {
                Class<?> fm2 = XposedHelpers.findClass("android.hardware.face.FaceManager", lp.classLoader);
                XposedBridge.hookAllMethods(fm2, "enroll", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        StringBuilder sb = new StringBuilder("[FaceHat] FaceManager.enroll(");
                        if (p.args != null) {
                            for (int i = 0; i < p.args.length; i++) {
                                if (i > 0) sb.append(',');
                                Object a = p.args[i];
                                if (a == null) sb.append("null");
                                else if (a instanceof byte[]) sb.append("bytes[").append(((byte[]) a).length).append(']');
                                else sb.append(a);
                            }
                        }
                        log(sb.append(") called").toString());
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        log("[FaceHat] FaceManager.enroll -> " + p.getResult()
                                + (p.hasThrowable() ? " THROW " + p.getThrowable() : ""));
                    }
                });
                log("enroll call probe installed");
            } catch (Throwable t) {
                log("enroll probe failed: " + t);
            }
        } catch (Throwable t) {
            log("install failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log("[" + TAG + "] " + s);
        } catch (Throwable ignored) {
        }
    }
}
