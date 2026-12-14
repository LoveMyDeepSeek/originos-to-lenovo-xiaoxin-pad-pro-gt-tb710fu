// ============================================================
//  Cross-vendor ROM port fixes
//  SPDX-License-Identifier: GPL-3.0-or-later
//  License: GPLv3 + 禁止商业售卖/禁止加密闭源
//  本项目完全免费，如果你花钱购买了这套移植包，说明你被骗了！
// ============================================================

package com.tb710.fixall;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;

import dalvik.system.BaseDexClassLoader;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * QSUI 修复（原独立模块 com.tb710.qsuifix 合并进来的版本，2026-11-22）。
 *
 * 原作者那份 APK 只有一个类 com.tb710.qsuifix.Hook（16,837 B，入口类 Hook implements
 * IXposedHookLoadPackage），逻辑就三件事，这里逐条按原样移植（不是重写行为）：
 *
 *   A. 「设置」com.android.settings
 *      com.vivo.settings.secondaryui.utils.SystemPropertiesFacade#isPadDevices() → 恒 true
 *      （让平板形态的二级设置页生效：横屏「更多WLAN/蓝牙设置」不再点不动）
 *
 *   B. 「系统界面」com.android.systemui —— 两处，都靠 SystemUI 的插件 ClassLoader 加载进来：
 *      B1. com.vivo.systemuiplugin.common.utils.SystemPropertiesFacade#isPadDevices() → 恒 true
 *      B2. connbase 连接中心卡片：
 *          - l0.x0#o(int, ViewGroup) 整个替换：先 clearMaterial()，再套一个
 *            圆角半径 = 参数(<=0 时取 55f)、颜色 0x45E0E0EB 的 GradientDrawable
 *          - com.vivo.connbase.sysui.ControlLayout#f(Context) hook 之后：
 *            找 id=control_device_view 的子 View，若 topMargin>0 且 bottomMargin==0
 *            就把 bottomMargin 补成 topMargin（上下留白对称）
 *      SystemUI 的插件是后来动态 new BaseDexClassLoader 装进来的，所以还要挂
 *      BaseDexClassLoader 的构造器监听：每来一个新 ClassLoader 就再试一次，直到两处都挂上。
 *
 * 与 fixall 里其它入口的关系：完全独立，互不引用。scope 只要 com.android.settings /
 * com.android.systemui 两个包（都已在 fixall 的 scope 里）。
 */
public class QSUIHook implements IXposedHookLoadPackage {

    private static final String SETTINGS_PKG = "com.android.settings";
    private static final String SYSUI_PKG = "com.android.systemui";

    private static final String CLS_SETTINGS_FACADE = "com.vivo.settings.secondaryui.utils.SystemPropertiesFacade";
    private static final String CLS_PLUGIN_FACADE = "com.vivo.systemuiplugin.common.utils.SystemPropertiesFacade";
    private static final String CLS_CONNBASE_PILL = "l0.x0";
    private static final String CLS_CONNBASE_CTRL = "com.vivo.connbase.sysui.ControlLayout";

    /** 原模块里的固定圆角（px）与卡片底色 0x45E0E0EB */
    private static final float DEFAULT_RADIUS = 55.0f;
    private static final int CARD_COLOR = 1173089259;

    /** 原模块里 control_device_view 的 fallback id（资源表里取不到时用） */
    private static final int FALLBACK_CTRL_ID = 2131296350;

    private static volatile boolean sPluginHooked = false;
    private static volatile boolean sConnbaseHooked = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (lpparam == null || lpparam.packageName == null) {
            return;
        }
        try {
            if (SETTINGS_PKG.equals(lpparam.packageName)) {
                hookSettingsSecondaryUi(lpparam.classLoader);
            } else if (SYSUI_PKG.equals(lpparam.packageName)) {
                tryHookPlugins(lpparam.classLoader);
                // 插件是后加载的：盯住每个新建的 dex 类加载器，挂一个试一个
                XposedBridge.hookAllConstructors(BaseDexClassLoader.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (sPluginHooked && sConnbaseHooked) {
                                return;
                            }
                            if (param.thisObject instanceof ClassLoader) {
                                tryHookPlugins((ClassLoader) param.thisObject);
                            }
                        } catch (Throwable t) {
                            log("watcher err: " + t);
                        }
                    }
                });
            }
        } catch (Throwable t) {
            // 谁炸了都不能带走 fixall 的其它入口
            log("handleLoadPackage(" + lpparam.packageName + ") err: " + t);
        }
    }

    // ------------------------------------------------------------------
    // A. 设置
    // ------------------------------------------------------------------

    private static void hookSettingsSecondaryUi(ClassLoader cl) {
        Class<?> c = findClass(CLS_SETTINGS_FACADE, cl);
        if (c == null) {
            return;
        }
        try {
            XposedHelpers.findAndHookMethod(c, "isPadDevices",
                    XC_MethodReplacement.returnConstant(Boolean.TRUE));
            log("Fixall qsui: hooked Settings " + CLS_SETTINGS_FACADE + "#isPadDevices -> true");
        } catch (Throwable t) {
            log("hooked Settings facade err: " + t);
        }
    }

    // ------------------------------------------------------------------
    // B. SystemUI（含插件 / connbase）
    // ------------------------------------------------------------------

    private static void tryHookPlugins(ClassLoader cl) {
        if (cl == null) {
            return;
        }
        if (!sPluginHooked) {
            Class<?> c = findClass(CLS_PLUGIN_FACADE, cl);
            if (c != null) {
                try {
                    XposedHelpers.findAndHookMethod(c, "isPadDevices",
                            XC_MethodReplacement.returnConstant(Boolean.TRUE));
                    sPluginHooked = true;
                    log("Fixall qsui: hooked plugin " + CLS_PLUGIN_FACADE + "#isPadDevices -> true");
                } catch (Throwable t) {
                    log("hooked plugin facade err: " + t);
                }
            }
        }
        if (sConnbaseHooked) {
            return;
        }
        Class<?> pill = findClass(CLS_CONNBASE_PILL, cl);
        Class<?> ctrl = findClass(CLS_CONNBASE_CTRL, cl);
        if (pill == null || ctrl == null) {
            return;
        }
        try {
            // B2-1 圆角胶囊背景：整体替换 l0.x0#o(int, ViewGroup)
            XposedHelpers.findAndHookMethod(pill, "o", Integer.TYPE, ViewGroup.class,
                    new XC_MethodReplacement() {
                        @Override
                        protected Object replaceHookedMethod(MethodHookParam param) {
                            try {
                                int radius = ((Integer) param.args[0]).intValue();
                                ViewGroup vg = (ViewGroup) param.args[1];
                                if (vg == null) {
                                    return null;
                                }
                                try {
                                    XposedHelpers.callMethod(vg, "clearMaterial");
                                } catch (Throwable ignored) {
                                }
                                float f = radius > 0 ? radius : DEFAULT_RADIUS;
                                GradientDrawable bg = new GradientDrawable();
                                bg.setShape(GradientDrawable.RECTANGLE);
                                bg.setCornerRadius(f);
                                bg.setColor(CARD_COLOR);
                                vg.setBackground(bg);
                            } catch (Throwable t) {
                                log("connbase pill err: " + t);
                            }
                            return null;
                        }
                    });

            // B2-2 上下留白对称：ControlLayout#f(Context) 之后补 bottomMargin
            XposedHelpers.findAndHookMethod(ctrl, "f", Context.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        ViewGroup vg = (ViewGroup) param.thisObject;
                        Context ctx = (Context) param.args[0];
                        int id = ctx.getResources().getIdentifier(
                                "control_device_view", "id", "com.vivo.connbase.sysui");
                        if (id == 0) {
                            id = FALLBACK_CTRL_ID;
                        }
                        View v = vg.findViewById(id);
                        if (v == null || !(v.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
                            return;
                        }
                        ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
                        if (lp.topMargin <= 0 || lp.bottomMargin != 0) {
                            return;
                        }
                        lp.bottomMargin = lp.topMargin;
                        v.setLayoutParams(lp);
                    } catch (Throwable ignored) {
                    }
                }
            });
            sConnbaseHooked = true;
            log("Fixall qsui: hooked " + CLS_CONNBASE_PILL + "#o & " + CLS_CONNBASE_CTRL + "#f");
        } catch (Throwable t) {
            log("connbase hook err: " + t);
        }
    }

    // ------------------------------------------------------------------

    private static Class<?> findClass(String name, ClassLoader cl) {
        try {
            return XposedHelpers.findClassIfExists(name, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String msg) {
        try {
            XposedBridge.log("MultiFix: " + msg);
        } catch (Throwable ignored) {
        }
    }
}
