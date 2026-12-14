package com.tb710.fixall;

import android.util.Log;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-20（大佬建议）：把 vdfs/handoff 相关 service 的 connect_channel 改成 4，跳过 DL 门禁。
 *
 * 背景：参考实现（另一款同厂平板）在 `com.vivo.connect.ConnectOptions$Builder.build()` 里把
 *   com.vivo.handoff.SERVICE
 *   com.vivo.handoff.SERVICE_WLAN
 *   com.vivo.vdfs.device.connect.BR
 *   com.vivo.vdfs.device.connect.P2P
 * 的 connect_channel 改成 4（原值 0/1），之后跨设备文件大小、日期都正常。
 *
 * 本版本先"探测+强制"一体：每条 build() 都打一行日志（serviceId / 原 channel / 改后 channel），
 * 命中四个 service 就强制写 4。若发现连接反而变差，在 LSPosed 里禁用本模块即可回滚。
 */
public class ChannelForce implements IXposedHookLoadPackage {

    private static final String TAG = "[ChannelForce] ";
    private static final String PKG = "com.vivo.connbase";
    private static final String CLS_OPTS = "com.vivo.connect.ConnectOptions";
    private static final String CLS_BUILDER = "com.vivo.connect.ConnectOptions$Builder";

    /** 大佬点名要改成 4 的 service（带 com.vivo. 前缀，与 dex 里的常量一致） */
    private static final Set<String> TARGET = new HashSet<>(Arrays.asList(
            "com.vivo.handoff.SERVICE",
            "com.vivo.handoff.SERVICE_WLAN",
            "com.vivo.vdfs.device.connect.BR",
            "com.vivo.vdfs.device.connect.P2P"
    ));

    private static final int FORCE_CHANNEL = 4;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!PKG.equals(lp.packageName)) return;

        try {
            XposedHelpers.findAndHookMethod(CLS_BUILDER, lp.classLoader, "build", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        Object opts = p.getResult();
                        if (opts == null || !CLS_OPTS.equals(opts.getClass().getName())) return;

                        String service = (String) XposedHelpers.getObjectField(opts, "serviceId");
                        int before = XposedHelpers.getIntField(opts, "connectChannel");
                        boolean hit = service != null && TARGET.contains(service);

                        if (hit && before != FORCE_CHANNEL) {
                            XposedHelpers.setIntField(opts, "connectChannel", FORCE_CHANNEL);
                            log("channel " + before + " -> " + FORCE_CHANNEL + " for " + service);
                        } else {
                            log("channel " + before + (hit ? " (already " + FORCE_CHANNEL + ")" : "")
                                    + " service=" + service);
                        }
                    } catch (Throwable t) {
                        log("build hook body failed: " + t);
                    }
                }
            });
            log("ConnectOptions$Builder.build hook installed");
        } catch (Throwable t) {
            log("hook install failed: " + t);
        }
    }

    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("ChannelForce", s);
        } catch (Throwable ignored) {
        }
    }
}
