package com.tb710.softcipher;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Messenger;
import android.net.wifi.WifiAvailableChannel;
import android.net.wifi.WifiManager;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class Hook implements IXposedHookLoadPackage {
    private static final String TAG = "[SoftCipher] ";
    private static final String TARGET_PKG = "com.vivo.connbase";
    private static final int SUPPORTED_VERSION = 3101;

    /**
     * 2026-11-21 M2 取证开关：设备上存在 /data/local/tmp/cfc_probe_on 时，
     * 把**每一笔** connect 的完整参数（devName / dd / options JSON）打进日志，
     * 用来抓「连接中心→开始通信共享」按钮对应的 service_id / data_amount / connect_channel。
     * 用完 `rm /data/local/tmp/cfc_probe_on` 即关闭，不需要重编、不需要重启。
     */
    private static final java.io.File CFC_PROBE = new java.io.File("/data/local/tmp/cfc_probe_on");

    private static String trunc(String s, int n) {
        if (s == null) return "null";
        return s.length() <= n ? s : s.substring(0, n) + "...(trunc " + s.length() + ")";
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (!TARGET_PKG.equals(lp.packageName) || !TARGET_PKG.equals(lp.processName)) return;
        log("v7 native sharing routes and regulatory GO channels loaded pid=" + android.os.Process.myPid());
        try {
            Class<?> callback = XposedHelpers.findClass("com.vivo.connbase.IConnectionCallback", lp.classLoader);
            XposedHelpers.findAndHookMethod("com.vivo.connbase.VivoConnectService$Client", lp.classLoader,
                    "connect", Messenger.class, String.class, String.class, String.class, callback,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                String options = (String) param.args[3];
                                if (CFC_PROBE.exists()) {
                                    log("CONNECT_PROBE dev=" + param.args[1] + " dd=" + param.args[2]
                                            + " json=" + trunc(options, 1200));
                                }
                                if (options == null) return;
                                JSONObject parsed = new JSONObject(options);
                                int channel = parsed.optInt("connect_channel", -1);
                                int amount = parsed.optInt("data_amount", Integer.MIN_VALUE);
                                String service = parsed.optString("service_id", "");
                                int mode = parsed.optInt("transfer_mode", -1);
                                if (!isCandidate(service, channel, amount)
                                        && !isSharingCandidate(service, channel, amount, mode)) return;
                                Context context = (Context) XposedHelpers.callStaticMethod(
                                        XposedHelpers.findClass("com.vivo.connbase.App", lp.classLoader), "getInstance");
                                PackageInfo installed = context.getPackageManager().getPackageInfo(TARGET_PKG, 0);
                                if (installed.getLongVersionCode() != SUPPORTED_VERSION) return;
                                String deviceId = (String) param.args[2];
                                if (!isTrustedPeer(context, deviceId, lp.classLoader)) return;
                                parsed.put("connect_channel", 4);
                                // 2026-11-20（logs\184）：手机端日志里有
                                //   `connectedDeviceInfo: noNeedSecService = false`
                                // 反编译定位：这个布尔是从 **extra_info 这个 JSON 串**里 optBoolean 出来的
                                // （同一段代码里解析 brOnly / isAutoConnect / originalPkg / isP2PPreempt），
                                // 所以要把键塞进 extra_info 内部，不是塞在 options 顶层。
                                parsed.put("noNeedSecService", true);
                                String extraInfo = parsed.optString("extra_info", "");
                                if (extraInfo.length() > 1) {
                                    try {
                                        JSONObject inner = new JSONObject(extraInfo);
                                        inner.put("noNeedSecService", true);
                                        parsed.put("extra_info", inner.toString());
                                    } catch (Throwable ignored) {
                                    }
                                }
                                // SERVICE_WLAN 原本要一条独立数据通道（data_amount=1）；
                                // 字段缺失时（见 isCandidate 里的 -1 兼容）按 service 名兜底
                                if (channel == 1 || "com.vivo.handoff.SERVICE_WLAN".equals(service)) {
                                    parsed.put("data_amount", 1);
                                }
                                param.args[3] = parsed.toString();
                                log("native route service=" + service + " channel=" + channel
                                        + "->4 noNeedSec=true trustedBond=true");
                            } catch (Throwable error) {
                                log("native route unchanged error=" + error.getClass().getSimpleName());
                            }
                        }
                    });
            log("native connect route hook installed");
        } catch (Throwable error) {
            log("native connect route hook failed=" + error.getClass().getSimpleName());
        }
        try {
            XposedHelpers.findAndHookMethod("com.vivo.connbase.VivoConnectService", lp.classLoader,
                    "handlerOnFinishConnect", int.class, String.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            log("native connection event status=" + param.args[0] + " service=" + param.args[2]
                                    + " error=" + param.hasThrowable());
                        }
                    });
        } catch (Throwable error) {
            log("connection observation unavailable=" + error.getClass().getSimpleName());
        }
        // ⚠️ 2026-11-20（大佬回复，logs\183）：**不要**再钉 `com.vivo.handoff.core.j5.e#j()`（cipher node readiness）。
        //   参考实现（另一款同厂平板）同样缺少该安全服务，靠"对 4 个服务把 connect_channel 改 4"打通，
        //   从来没碰过 `vdfs.device.discovery`，也没把 readiness 钉成 true。
        //   我们硬钉 true 会强行走进 `1005WlanDiscoveryUseCase` 的密钥协商分支，本地又拿不出合法协商参数
        //   ⇒ 对端回 `remoteKeyAgreementParams:null` ⇒ 必现 226。
        //   代码保留但默认关闭（HonsCipherReadyFix=false），需要时再打开对比。
        if (false) {
            try {
                Class<?> cipherNode = XposedHelpers.findClass("com.vivo.handoff.core.j5.e", lp.classLoader);
                XposedBridge.hookAllMethods(cipherNode, "j", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (Boolean.FALSE.equals(param.getResult())) {
                                param.setResult(Boolean.TRUE);
                                log("cipher node readiness forced true");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
                log("cipher node readiness hook installed (disabled by default)");
            } catch (Throwable error) {
                log("cipher node readiness hook failed=" + error.getClass().getSimpleName());
            }
        }
        try {
            XposedHelpers.findAndHookMethod("com.vivo.connbase.wifi.p2p.WifiP2pServerImpl", lp.classLoader,
                    "O0", int.class, int.class, boolean.class, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.hasThrowable()) return;
                            try {
                                Context context = (Context) XposedHelpers.callStaticMethod(
                                        XposedHelpers.findClass("com.vivo.connbase.App", lp.classLoader), "getInstance");
                                PackageInfo installed = context.getPackageManager().getPackageInfo(TARGET_PKG, 0);
                                if (installed.getLongVersionCode() != SUPPORTED_VERSION) return;
                                WifiManager wifi = context.getSystemService(WifiManager.class);
                                if (wifi == null) return;
                                int selected = (Integer) param.getResult();
                                int currentFrequency = XposedHelpers.getIntField(param.thisObject, "y");
                                int remoteFrequency = (Integer) param.args[1];
                                // 2026-11-19（logs\183）：不要写死信道。按《AI移植系统教程》§五的做法，
                                // 现查"系统允许 + 可用"的 Wi-Fi Direct GO 信道；5GHz 优先，不行再退 2.4GHz。
                                // 本机实测（cmd wifi get-allowed-channel）：GO 允许 5745..5825（149-165），2.4G 全允许。
                                int[] allowed5 = null, usable5 = null, allowed24 = null, usable24 = null;
                                try {
                                    allowed5 = channelFrequencies(
                                            wifi.getAllowedChannels(6, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO));
                                    usable5 = channelFrequencies(
                                            wifi.getUsableChannels(6, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO));
                                } catch (Throwable ignored) {
                                }
                                try {
                                    allowed24 = channelFrequencies(
                                            wifi.getAllowedChannels(1, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO));
                                    usable24 = channelFrequencies(
                                            wifi.getUsableChannels(1, WifiAvailableChannel.OP_MODE_WIFI_DIRECT_GO));
                                } catch (Throwable ignored) {
                                }
                                int corrected = selectGoChannel(selected, currentFrequency, remoteFrequency,
                                        allowed5, usable5, allowed24, usable24);
                                log("GO channel probe: selected=" + selected
                                        + " local=" + currentFrequency + " remote=" + remoteFrequency
                                        + " allowed5=" + Arrays.toString(allowed5)
                                        + " usable5=" + Arrays.toString(usable5)
                                        + " allowed24=" + (allowed24 == null ? "null" : String.valueOf(allowed24.length)));
                                if (corrected != selected) {
                                    param.setResult(corrected);
                                    log("regulatory GO channel=" + selected + "->" + corrected + " native_auth_unchanged=true");
                                }
                            } catch (Throwable error) {
                                log("GO channel unchanged error=" + error.getClass().getSimpleName());
                            }
                        }
                    });
            log("regulatory GO channel hook installed");
        } catch (Throwable error) {
            log("GO channel hook unavailable=" + error.getClass().getSimpleName());
        }
    }

    private static int[] channelFrequencies(List<WifiAvailableChannel> channels) {
        int[] frequencies = new int[channels.size()];
        for (int index = 0; index < channels.size(); index++) frequencies[index] = channels.get(index).getFrequencyMhz();
        return frequencies;
    }

    /**
     * 2026-11-19（logs\183）：按"系统允许 + 可用"的信道选 GO，5GHz 优先、2.4GHz 兜底。
     * 顺序：原选中的 → 对端当前频率 → 本端当前频率 → 任一 5GHz（149-165 优先）→ 2.4GHz（ch6 优先）→ 原样。
     * 两套数组都可能是 null（没有权限/查询失败），那就退回原值，绝不乱改。
     */
    private static int selectGoChannel(int selected, int localFrequency, int remoteFrequency,
            int[] allowed5, int[] usable5, int[] allowed24, int[] usable24) {
        int selectedFrequency = channelToFrequency(selected);
        if (isGo5(selectedFrequency, allowed5, usable5)) return selected;
        if (isGo5(remoteFrequency, allowed5, usable5)) return frequencyToChannel(remoteFrequency);
        if (isGo5(localFrequency, allowed5, usable5)) return frequencyToChannel(localFrequency);
        Integer best5 = bestChannel(allowed5, usable5, 5745, 5825, 5180, 5885, -1);
        if (best5 != null) return best5.intValue();
        if (isGo24(remoteFrequency, allowed24, usable24)) return frequencyToChannel(remoteFrequency);
        if (isGo24(localFrequency, allowed24, usable24)) return frequencyToChannel(localFrequency);
        Integer best24 = bestChannel(allowed24, usable24, 2437, 2437, 2412, 2484, 1);
        if (best24 != null) return best24.intValue();
        Integer any24 = bestChannel(allowed24, usable24, 2412, 2472, 2412, 2484, 1);
        if (any24 != null) return any24.intValue();
        return selected;
    }

    /**
     * @param preferLow/preferHigh 优先区间（频率），在这区间里挑第一个"允许且可用"的
     * @param step 1 表示按频率递增找，-1 表示递减找
     */
    private static Integer bestChannel(int[] allowed, int[] usable, int preferLow, int preferHigh,
            int minFrequency, int maxFrequency, int step) {
        if (allowed == null || usable == null) return null;
        Integer best = pick(allowed, usable, preferLow, preferHigh, step);
        if (best != null) return best;
        int low = Math.min(minFrequency, maxFrequency);
        int high = Math.max(minFrequency, maxFrequency);
        return pick(allowed, usable, low, high, step);
    }

    private static Integer pick(int[] allowed, int[] usable, int low, int high, int step) {
        int[] sorted = usable.clone();
        Arrays.sort(sorted);
        for (int index = 0; index < sorted.length; index++) {
            int position = step < 0 ? sorted.length - 1 - index : index;
            int frequency = sorted[position];
            if (frequency < low || frequency > high) continue;
            if (contains(allowed, frequency)) return Integer.valueOf(frequencyToChannel(frequency));
        }
        return null;
    }

    private static boolean isGo5(int frequency, int[] allowed, int[] usable) {
        return frequency >= 5180 && frequency <= 5885 && contains(allowed, frequency) && contains(usable, frequency);
    }

    private static boolean isGo24(int frequency, int[] allowed, int[] usable) {
        return frequency >= 2412 && frequency <= 2484 && contains(allowed, frequency) && contains(usable, frequency);
    }

    private static int channelToFrequency(int channel) {
        if (channel <= 0) return -1;
        if (channel >= 1 && channel <= 14) return 2407 + channel * 5;
        if (channel >= 32 && channel <= 177) return 5000 + channel * 5;
        return -1;
    }

    private static int frequencyToChannel(int frequency) {
        if (frequency >= 2412 && frequency <= 2484) return (frequency - 2407) / 5;
        if (frequency >= 5180 && frequency <= 5885) return (frequency - 5000) / 5;
        return frequency;
    }

    private static boolean contains(int[] frequencies, int requested) {
        if (frequencies == null || requested <= 0) return false;
        for (int frequency : frequencies) if (frequency == requested) return true;
        return false;
    }

    /**
     * 2026-11-19 修正（logs\182）：connbase 3.1.0.1 在实际 connect 时**不带 connect_channel 字段**
     * （日志里 opt 只有 transfer_mode/service_id/data_amount/…），optInt 取默认值 -1，
     * 原来的 "channel == 0" 判断永远不成立 ⇒ 路由没被改成 4 ⇒ 文件正文走加密通道，
     * 表现就是「缩略图/列表能出，打开文件提示破损」。这里把"字段缺失(-1)"当成默认的 0/1。
     */
    private static boolean isCandidate(String service, int channel, int amount) {
        boolean channelAbsent = channel == -1;
        return ("com.vivo.handoff.SERVICE".equals(service)
                    && (channelAbsent || channel == 0) && amount == 0)
                || ("com.vivo.handoff.SERVICE_WLAN".equals(service)
                    && (channelAbsent || channel == 1) && amount == -1);
    }

    private static boolean isSharingCandidate(String service, int channel, int amount, int mode) {
        boolean channelAbsent = channel == -1;
        return (channelAbsent || channel == 0) && mode == 1
                && (("com.vivo.vdfs.device.connect.BR".equals(service) && amount == 0)
                || ("com.vivo.vdfs.device.connect.P2P".equals(service) && amount == 1));
        // 注：`com.vivo.vdfs.device.discovery`（data_amount=1）暂不改 channel，
        // 它现在返回 226 且会让整条通道掉线（logs\182 §5）。改它有可能连带弄坏
        // 目前还能用的 PC 办公套件 vdfs 通道，所以先不动，等机主决定要不要试。
    }

    private static boolean isTrustedPeer(Context context, String deviceId, ClassLoader loader) {
        if (deviceId == null || deviceId.isEmpty()) return false;
        Class<?> cacheType = XposedHelpers.findClass("com.vivo.connbase.nfc.a$e", loader);
        Object cache = XposedHelpers.callStaticMethod(cacheType, "g");
        Object peer = XposedHelpers.callMethod(cache, "e", deviceId);
        if (peer == null || !Boolean.TRUE.equals(XposedHelpers.callMethod(peer, "f"))) return false;
        String address = (String) XposedHelpers.callMethod(peer, "a");
        if (address == null || !BluetoothAdapter.checkBluetoothAddress(address)) return false;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        return adapter != null && adapter.isEnabled()
                && adapter.getRemoteDevice(address).getBondState() == BluetoothDevice.BOND_BONDED;
    }

    private static void log(String message) {
        XposedBridge.log(TAG + message);
    }
}
