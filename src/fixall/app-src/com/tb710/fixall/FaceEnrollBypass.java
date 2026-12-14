package com.tb710.fixall;

import android.util.Log;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-20: vivo 鐨勫綍鍏ユ祦绋嬩細鍏堣皟 FaceManager.sendCommand(...)锛岃€屾鏋朵晶閭ｆ潯璺杩? *   vendor.vivo.hardware.biometrics.face@2.0::IBiometricsFace锛堟湰鏈烘病鏈夎繖涓?HIDL 鏈嶅姟锛夛紝
 *   浜庢槸鎶?"Face HAL not available"锛孉pp 鐩存帴鍒ゅ畾褰曞叆澶辫触銆? *
 * 鏈?hook 鍋氫袱浠朵簨锛? *  1) 鎶?FaceManagerWrapper.sendCommand(...) 鍙樻垚绌烘搷浣滐紙涓嶅啀瑙﹀彂閭ｆ潯娉ㄥ畾澶辫触鐨勮皟鐢級锛? *  2) 鎶?enroll / generateChallenge / 鍥炶皟鎵撶偣锛屾柟渚垮垽鏂烦杩囦箣鍚庤繕鑳戒笉鑳界户缁€? * 鍙奖鍝?com.vivo.faceunlock 杩涚▼锛岄殢鏃跺彲鍦?LSPosed 閲屽叧鎺夈€? */
public class FaceEnrollBypass implements IXposedHookLoadPackage {

    private static final String TAG = "[FaceEnroll] ";
    private static final String PKG = "com.vivo.faceunlock";
    private static final String WRAPPER = "com.vivo.faceunlock.wrapper.FaceManagerWrapper";

    /** 防止 ImageReader 被 GC 掉（surface 会随之失效）。 */
    private static Object HOLDER;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;

        try {
            XposedHelpers.findAndHookMethod(WRAPPER, lp.classLoader, "sendCommand",
                    int.class, int.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            log("sendCommand(" + p.args[0] + ", " + p.args[1] + ", " + p.args[2]
                                    + ") -> skipped (would need vivo HIDL face HAL)");
                            p.setResult(null);
                        }
                    });
            log("sendCommand hook installed");
        } catch (Throwable t) {
            log("sendCommand hook failed: " + t);
        }

        hookAll(WRAPPER, "startEnroll", lp);
        hookAll(WRAPPER, "generateChallenge", lp);

        // 本机 FaceManager 没有 preEnroll()（vivo 改了流程），App 拿不到 token，
        // startEnroll(token=null, surface=null) 直接走 "enrollment rejected/invalid tn" 分支。
        // 这里给它塞一个 32 字节占位 token（ArcSoft HAL 不校验 token 内容），让它真的去 enroll。
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(WRAPPER, lp.classLoader), "startEnroll",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            try {
                                if (p.args == null || p.args.length == 0) return;
                                if (p.args[0] != null) {
                                    Object tk = p.args[0];
                                    log("token present len=" + (tk instanceof byte[] ? ((byte[]) tk).length : -1));
                                    return;
                                }
                                // 现在 HIDL→AIDL 桥通了，HAL 能正常产 challenge，App 有机会自己签出
                                // 真 HAT。默认不再伪造（persist.tb710.facehat=1 才注入假 token）。
                                if (!"1".equals(faceHatEnabled())) {
                                    log("token null, no injection (persist.tb710.facehat=0)");
                                    return;
                                }
                                byte[] fake = makeHardwareAuthToken();
                                p.args[0] = fake;
                                log("injected placeholder HAT len=" + fake.length);
                            } catch (Throwable t) {
                                log("token inject failed: " + t);
                            }
                        }
                    });
            log("startEnroll token injector installed");
        } catch (Throwable t) {
            log("startEnroll token injector failed: " + t);
        }
        hookAll(WRAPPER, "stopEnroll", lp);
        hookAll(WRAPPER, "getEnrolledFacesSize", lp);
        hookAll(WRAPPER, "hasEnrolledTemplates", lp);

        // startEnroll(token, surface) 在 token==null 时直接 return（"enrollment rejected/invalid tn"），
        // 所以要看 preEnroll 到底有没有拿到 token，以及 FaceManager.enroll 有没有被真正调用。
        try {
            XposedHelpers.findAndHookMethod("android.hardware.face.FaceManager", lp.classLoader,
                    "preEnroll", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            Object r = p.getResult();
                            String desc;
                            if (r == null) desc = "null";
                            else if (r instanceof byte[]) desc = "len=" + ((byte[]) r).length;
                            else desc = String.valueOf(r);
                            log("preEnroll -> " + desc
                                    + (p.hasThrowable() ? " throw=" + p.getThrowable() : ""));
                        }
                    });
            log("preEnroll hook installed");
        } catch (Throwable t) {
            log("preEnroll hook failed: " + t);
        }

        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass("android.hardware.face.FaceManager",
                    lp.classLoader), "enroll", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    StringBuilder sb = new StringBuilder("FaceManager.enroll args:");
                    for (int i = 0; i < p.args.length; i++) {
                        Object a = p.args[i];
                        sb.append(' ').append(i).append('=');
                        if (a == null) sb.append("null");
                        else if (a instanceof byte[]) sb.append("bytes[").append(((byte[]) a).length).append(']');
                        else sb.append(a.getClass().getSimpleName());
                    }
                    log(sb.toString());
                    // 第 5 个参数（index 5）是预览 surface，App 传的是 null；
                    // HAL 因此直接回 onError(TIMEOUT) 并且根本不打开相机。
                    // 这里塞一个 ImageReader 的 surface 来验证「HAL 是否必须有 surface」。
                    try {
                        if (p.args.length > 5 && p.args[5] == null) {
                            android.media.ImageReader r = android.media.ImageReader.newInstance(
                                    640, 480, android.graphics.ImageFormat.PRIVATE, 2);
                            HOLDER = r;
                            p.args[5] = r.getSurface();
                            log("injected ImageReader surface 640x480 into FaceManager.enroll");
                        } else if (p.args.length > 5) {
                            log("surface already present: " + p.args[5].getClass().getSimpleName());
                        }
                    } catch (Throwable t2) {
                        log("surface inject failed: " + t2);
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    log("FaceManager.enroll -> " + (p.hasThrowable() ? "throw " + p.getThrowable() : "ok"));
                }
            });
            log("FaceManager.enroll hook installed");
        } catch (Throwable t) {
            log("FaceManager.enroll hook failed: " + t);
        }
        // vivo 的 FaceService 在 isHardwareDetected 里走 HidlToAidlSensorAdapter（要 vivo 私有 HIDL），
        // 本机没有那个服务，于是恒返回 false，App 直接放弃录入。这里在 App 进程内强制为 true。
        try {
            XposedHelpers.findAndHookMethod("android.hardware.face.FaceManager", lp.classLoader,
                    "isHardwareDetected", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            log("isHardwareDetected -> forced true");
                            p.setResult(Boolean.TRUE);
                        }
                    });
            log("isHardwareDetected hook installed");
        } catch (Throwable t) {
            log("isHardwareDetected hook failed: " + t);
        }
    }

    /** persist.tb710.facehat=1 时才注入伪造 HAT（默认关，让 App 走真 keystore 路径）。 */
    private static String faceHatEnabled() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method m = sp.getMethod("get", String.class, String.class);
            return String.valueOf(m.invoke(null, "persist.tb710.facehat", "0"));
        } catch (Throwable t) {
            return "0";
        }
    }

    /**
     * 构造 HardwareAuthToken 字节数组。实测本机 framework 的 HardwareAuthTokenUtils
     * 把 mac 读在 srcPos=37（length=32），所以总长必须是 69 字节：
     * challenge(8) + userId(8) + authenticatorId(8) + authenticatorType(4) + timestamp(8) + version(1) + mac(32)。
     * 68 字节会让 toHardwareAuthToken 抛 ArrayIndexOutOfBounds，直接干掉 system_server。
     */
    private static byte[] makeHardwareAuthToken() {
        byte[] b = new byte[69];
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.putLong(1L);                                        // challenge
        bb.putLong(0L);                                        // userId
        bb.putLong(1L);                                        // authenticatorId
        bb.putInt(2);                                          // authenticatorType (2 = FACE)
        bb.putLong(System.currentTimeMillis() * 1000L);         // timestamp (µs)
        return b;                                              // version 0 + mac 全 0
    }

    private static void hookAll(String cls, String method, XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedBridge.hookAllMethods(XposedHelpers.findClass(cls, lp.classLoader), method,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            StringBuilder sb = new StringBuilder(method).append('(');
                            if (p.args != null) {
                                for (int i = 0; i < p.args.length; i++) {
                                    Object a = p.args[i];
                                    if (i > 0) sb.append(", ");
                                    if (a == null) sb.append("null");
                                    else if (a instanceof byte[]) sb.append("bytes[").append(((byte[]) a).length).append(']');
                                    else if (a instanceof String) sb.append('"').append(a).append('"');
                                    else sb.append(a.getClass().getSimpleName());
                                }
                            }
                            sb.append(") -> ").append(p.hasThrowable()
                                    ? "throw " + p.getThrowable() : String.valueOf(p.getResult()));
                            log(sb.toString());
                        }
                    });
        } catch (Throwable t) {
            log("hook " + method + " failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("FaceEnroll", s);
        } catch (Throwable ignored) {
        }
        // App 进程写不了 /data/system，写自己的 de 目录（该目录里已有别的 hook 的日志文件）
        try {
            java.io.File d = new java.io.File("/data/user_de/0/com.vivo.faceunlock");
            if (!d.exists()) d.mkdirs();
            java.io.File f = new java.io.File(d, "faceenroll_probe.log");
            if (f.length() > 1024 * 1024) f.delete();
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
