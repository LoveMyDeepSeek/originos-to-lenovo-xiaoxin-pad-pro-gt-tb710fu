package com.tb710.fixall;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * vivo 互传（com.vivo.share）扫码/发送弹窗「背景全透明」（2026-11-18）。
 *
 * 现象：相册里选图 → 分享 → 「vivo互传」弹窗，弹窗背景完全透明，文字飘在暗化的相册上。
 * 根因：该弹窗走 vivo 的「高级材质」模糊分支：
 *   com.vivo.share.view.dialog.scanner.a 构造函数里
 *     if (com.originui.core.utils.h.r(getContext())) {
 *         q0.f cfg = ...; com.originui.core.utils.h.y(this.T, 6, cfg, true, true, false, false, new p());
 *     }
 *   h.r(Context) = h.q() && h.p(Context)：
 *     q() 反射 android.util.FtFeature.isFeatureSupport(...)（本机 true）
 *     p() = (materialType == 2)，即「高级材质」开（Settings.System.realtime_blur_state = 1，本机就是 1）
 *   模糊请求在本机永远失败（本机 SF blur 扩展没有区域，和 logs\114 / logs\116 同一类问题），
 *   回调 a$p.isBlurSuccess(false) 里执行 `T.setBackgroundColor(0)` ⇒ 背景被设成全透明。
 *   注意 T 在此之前已经 setBackgroundResource(radius_shape_four_corner_fold)（宽 ≥532dp 时），
 *   也就是说只要**不走模糊分支**，弹窗就是正常的不透明圆角卡片。
 *
 * 修法：只在本进程把 h.r(Context) 钉成 false ⇒ 走厂商自己的"非高级材质"分支（与关掉高级材质的设备观感一致）。
 * 依据 logs\172。
 */
public class ShareDialogFix implements IXposedHookLoadPackage {

    private static final String TAG = "fixall[vivoshare]";
    private static final String PKG_SHARE = "com.vivo.share";
    /** vivo originui 的模糊/材质工具类（未被混淆，方法名 r 稳定在同一版本内） */
    private static final String CLS_BLUR_UTILS = "com.originui.core.utils.h";
    private static final String M_SUPPORT = "r";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        try {
            if (lp == null || !PKG_SHARE.equals(lp.packageName)) {
                return;
            }
            Class<?> blur = XposedHelpers.findClass(CLS_BLUR_UTILS, lp.classLoader);
            XposedBridge.hookAllMethods(blur, M_SUPPORT, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(Boolean.FALSE);
                }
            });
            log("blur gate h.r() -> false（互传弹窗改走不透明分支）");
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
