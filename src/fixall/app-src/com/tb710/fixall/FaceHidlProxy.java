package com.tb710.fixall;

import android.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 2026-11-21：system_server 里的 HidlToAidlSensorAdapter 会去 hwservicemanager 找
 *   vendor.vivo.hardware.biometrics.face@2.0::IBiometricsFace
 * （本机没有这个 HIDL 服务），于是 isHardwareDetected 恒 false、队列被 face.hidl.* 客户端堵死。
 *
 * 这里用动态代理伪造这个接口对象（不注册真的 HIDL 服务）。
 *
 * ⚠️ 2026-11-21 02:19 的 system_server 崩溃就是这个代理造成的：
 *     HidlToAidlSessionAdapter.enumerateEnrollments() 里的 enumerate() 拿到 null，
 *     解箱成 int 时抛 NPE ⇒ system_server 重启 ⇒ LSPosed 判定「系统组件反复崩溃」⇒ 自动进安全模式
 *     ⇒ 所有 hook 不加载 ⇒ BiometricScheduler 卡在 "Cannot start next operation."。
 *   所以：**任何方法都不许给 null 代表基本类型/集合**，一律按返回类型给安全默认值。
 */
public class FaceHidlProxy implements IXposedHookLoadPackage {

    private static final String TAG = "[FaceHidlProxy] ";
    private static final String ADAPTER = "com.android.server.biometrics.sensors.face.hidl.HidlToAidlSensorAdapter";
    private static final String IFACE = "vendor.vivo.hardware.biometrics.face.V2_0.IBiometricsFace";

    private static final Set<String> SEEN = Collections.synchronizedSet(new HashSet<String>());

    private static Object proxy;

    /** setCallback 传进来的 HIDL 回调；generateChallenge 必须用它把 challenge 送回去。 */
    private static volatile Object callback;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!"android".equals(lp.packageName)) return;

        // 2026-11-21 02:38 实测：把这个代理关掉后 vivo 的 AIDL 会话仍然去调 HIDL 的 enumerate()，
        // 拿到 null 对象直接 NPE 崩 system_server（dropbox 有 dump）。⇒ 代理必须存在。
        // 真正要修的是 generateChallenge：返回 value=0 会被当成失败，App 侧 generateChallenge 变 null。
        try {
            Class<?> sp = XposedHelpers.findClass("android.os.SystemProperties", lp.classLoader);
            Object v = XposedHelpers.callStaticMethod(sp, "get", "persist.tb710.faceproxy", "1");
            if (!"1".equals(String.valueOf(v))) {
                log("disabled (persist.tb710.faceproxy=" + v + ")");
                return;
            }
        } catch (Throwable t) {
            log("prop check failed: " + t);
        }

        try {
            final Class<?> iface = XposedHelpers.findClass(IFACE, lp.classLoader);
            final Class<?> optionalUint64 = XposedHelpers.findClass(
                    "android.hardware.biometrics.face.V1_0.OptionalUint64", lp.classLoader);

            proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method m, Object[] a) {
                            String n = m.getName();
                            if (SEEN.add(n)) {
                                log("call " + n + " -> " + m.getReturnType().getSimpleName()
                                        + " args=" + java.util.Arrays.toString(a));
                            }
                            try {
                                if ("sendCommand".equals(n)) return 0;
                                if ("sendhandle".equals(n)) return 0;
                                if ("generateChallenge".equals(n)) {
                                    // HidlToAidlSessionAdapter.generateChallenge() 是 void：它只把
                                    // OptionalUint64.value 存进字段，然后靠
                                    // HidlToAidlCallbackConverter.onChallengeGenerated(long) 回调把 challenge 交给框架。
                                    // 只返回值、不回调 ⇒ 框架永远等不到 ⇒ App 侧 generateChallenge 得到 null。
                                    long v = (System.currentTimeMillis() & 0x7fffffffL);
                                    if (v == 0) v = 1;
                                    fireChallenge(v);
                                    Object o = optionalUint64.getDeclaredConstructor().newInstance();
                                    java.lang.reflect.Field f = optionalUint64.getDeclaredField("value");
                                    f.setAccessible(true);
                                    f.setLong(o, v);
                                    log("generateChallenge -> " + v);
                                    return o;
                                }
                                if ("setCallback2".equals(n) || "setCallback".equals(n)) {
                                    if (a != null && a.length > 0) {
                                        callback = a[0];
                                        log("callback captured: " + (callback == null ? "null"
                                                : callback.getClass().getName()));
                                    }
                                    Object o = optionalUint64.getDeclaredConstructor().newInstance();
                                    java.lang.reflect.Field f = optionalUint64.getDeclaredField("value");
                                    f.setAccessible(true);
                                    f.setLong(o, 1L);
                                    return o;
                                }
                                if ("interfaceChain".equals(n)) {
                                    ArrayList<String> l = new ArrayList<String>();
                                    l.add("vendor.vivo.hardware.biometrics.face@2.0::IBiometricsFace");
                                    l.add("android.hardware.biometrics.face@1.0::IBiometricsFace");
                                    l.add("android.hidl.base@1.0::IBase");
                                    return l;
                                }
                                if ("interfaceDescriptor".equals(n)) {
                                    return "vendor.vivo.hardware.biometrics.face@2.0::IBiometricsFace";
                                }
                                if ("getHashChain".equals(n)) {
                                    ArrayList<byte[]> l = new ArrayList<byte[]>();
                                    l.add(new byte[32]);
                                    l.add(new byte[32]);
                                    l.add(new byte[32]);
                                    return l;
                                }
                                if ("linkToDeath".equals(n) || "unlinkToDeath".equals(n)) return true;
                                if ("equals".equals(n)) return p == (a != null && a.length > 0 ? a[0] : null);
                                if ("hashCode".equals(n)) return System.identityHashCode(p);
                                if ("toString".equals(n)) return "FaceHidlProxy";

                                // 兜底：按返回类型给安全默认值，绝不给基本类型返回 null
                                return defaultValue(m.getReturnType(), optionalUint64);
                            } catch (Throwable t) {
                                log("handler " + n + " failed: " + t);
                                return defaultValue(m.getReturnType(), optionalUint64);
                            }
                        }
                    });

            XposedBridge.hookAllMethods(XposedHelpers.findClass(ADAPTER, lp.classLoader),
                    "getIBiometricsFace", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            p.setResult(proxy);
                        }
                    });
            log("adapter hook installed (proxy=" + (proxy != null) + ")");

            // ---- 会话级取证：vivo 的 AIDL FaceProvider 到底把 generateChallenge/enroll 发给谁 ----
            for (String cn : new String[]{
                    "com.android.server.biometrics.sensors.face.hidl.HidlToAidlSessionAdapter",
                    "com.android.server.biometrics.sensors.face.aidl.AidlSession",
                    "com.android.server.biometrics.sensors.face.aidl.Session"}) {
                Class<?> c;
                try {
                    c = XposedHelpers.findClass(cn, lp.classLoader);
                } catch (Throwable t) {
                    log("no class " + cn);
                    continue;
                }
                log("found " + cn);
                traceAll(c);
            }

            installAidlSessionBridge(lp.classLoader);
        } catch (Throwable t) {
            log("failed: " + t);
        }
    }

    // ---- AIDL 会话直连（2026-11-21 10:30）----
    // vivo 的 FaceProvider 只有在 vivo HIDL 服务存在时才把 AidlSession 包成 HidlToAidlSessionAdapter，
    // 于是 enroll/authenticate 全打到代理上。而 AidlResponseHandler 本身就是 AIDL 的 ISessionCallback，
    // AidlSession 只是个壳（getSession()/hasContextMethods()）。所以直接把壳里的会话换成
    // 真 IFace.createSession(...) 的返回值，框架其余代码就会按 AIDL 语义工作。

    private static final java.util.Map<Integer, Object> SESSIONS =
            java.util.Collections.synchronizedMap(new java.util.HashMap<Integer, Object>());

    /** 给 HAL 的 dummy 预览 Surface（见 patchPreviewSurface 的注释）。 */
    private static volatile android.view.Surface DUMMY_SURFACE;
    private static volatile android.media.ImageReader DUMMY_READER;

    private static void installAidlSessionBridge(ClassLoader cl) {
        Class<?> aidlSession;
        try {
            aidlSession = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.face.aidl.AidlSession", cl);
        } catch (Throwable t) {
            log("bridge: no AidlSession (" + t + ")");
            return;
        }

        // 2026-11-22（GPT 交接结论 + logs\205）：不要再无条件把 hasContextMethods 钉成 true。
        // 能力必须取自**真实活着的** AIDL ISession：
        //   * hasContextMethods      要求 ISession 版本 >= 2
        //   * supportsFaceEnrollOptions 要求 ISession 版本 >= 4（framework 用 mHalInterfaceVersion 判断，
        //     HIDL 壳里该字段是 0 ⇒ 永远走 legacy Session::enroll / enrollWithContext，而这两个在
        //     ArcSoft 3.0.172265003.18 里是**无条件 stub**，只会打印 "enroll unsupport function!"；
        //     真实现是 Session::enrollWithOptions @0x458d0）。
        // 所以这里：现取真 session → 校验 binder 存活 → 读它的 getInterfaceVersion → 写回
        // mHalInterfaceVersion → 按阈值回答 true/false。顺带把死会话的缓存问题暴露出来。
        for (final String cap : new String[]{"hasContextMethods", "supportsFaceEnrollOptions"}) {
            try {
                XposedBridge.hookAllMethods(aidlSession, cap, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        try {
                            Object s = XposedHelpers.callMethod(p.thisObject, "getSession");
                            android.os.IBinder b = (android.os.IBinder) XposedHelpers.callMethod(s, "asBinder");
                            if (b == null || !b.isBinderAlive()) {
                                throw new IllegalStateException("dead session");
                            }
                            int v = (Integer) XposedHelpers.callMethod(s, "getInterfaceVersion");
                            XposedHelpers.setIntField(p.thisObject, "mHalInterfaceVersion", v);
                            boolean ok = v >= ("hasContextMethods".equals(cap) ? 2 : 4);
                            log("cap " + cap + " ISessionVersion=" + v + " -> " + ok);
                            p.setResult(Boolean.valueOf(ok));
                        } catch (Throwable t) {
                            log("cap " + cap + " failed " + t);
                            p.setResult(Boolean.FALSE);
                        }
                    }
                });
            } catch (Throwable t) {
                log("bridge: " + cap + " hook failed " + t);
            }
        }

        try {
            // vivo 的 HIDL 会话壳把 userId 钉在 USER_NONE(-10000)，框架用它建 client 会立刻失败
            // （实测：enroll 之后 0.4s 就 stopEnroll）。本机只有 user 0，直接归一。
            XposedBridge.hookAllMethods(aidlSession, "getUserId", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (r instanceof Integer && ((Integer) r) < 0) {
                        p.setResult(Integer.valueOf(0));
                    }
                }
            });
            log("bridge: getUserId normalized");
        } catch (Throwable t) {
            log("bridge: getUserId hook failed " + t);
        }

        try {
            // HAL 的回调都落在 AidlResponseHandler.on*（它本身就是 ISessionCallback）。
            // HAL 拒绝请求时只在这里留下 onError(...)，不追踪就完全看不见。
            Class<?> handler = XposedHelpers.findClass(
                    "com.android.server.biometrics.sensors.face.aidl.AidlResponseHandler", cl);
            for (java.lang.reflect.Method m : handler.getDeclaredMethods()) {
                final String n = m.getName();
                if (!n.startsWith("on")) continue;
                try {
                    XposedBridge.hookAllMethods(handler, n, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam p) {
                            log("CB " + n + argBrief(p.args));
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            log("bridge: response handler traced");
        } catch (Throwable t) {
            log("bridge: handler trace failed " + t);
        }

        try {
            XposedBridge.hookAllMethods(aidlSession, "getSession", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Object cur = p.getResult();
                    if (cur != null && !cur.getClass().getName().contains("HidlToAidlSessionAdapter")) {
                        return;   // 已经是真会话
                    }
                    Object real = realSession(p.thisObject, cl);
                    if (real != null) {
                        p.setResult(real);
                        log("getSession -> real AIDL session (was "
                                + (cur == null ? "null" : "HIDL adapter") + ")");
                    }
                }
            });
            log("bridge: AidlSession.getSession hook installed");
        } catch (Throwable t) {
            log("bridge: getSession hook failed " + t);
        }
    }

    /** 包一层，把每个 ISession 调用（含异常）打出来 —— HAL 出错时这是唯一看得见的线索。 */
    private static Object wrapSession(final Object real, ClassLoader cl) {
        try {
            final Class<?> iSession = XposedHelpers.findClass(
                    "android.hardware.biometrics.face.ISession", cl);
            return Proxy.newProxyInstance(cl, new Class<?>[]{iSession}, new InvocationHandler() {
                @Override
                public Object invoke(Object pr, Method m, Object[] a) throws Throwable {
                    String n = m.getName();
                    if ("toString".equals(n)) return "ISessionProxy";
                    if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(pr));
                    if ("equals".equals(n)) return Boolean.valueOf(pr == (a != null && a.length > 0 ? a[0] : null));
                    if ("enrollWithOptions".equals(n) && a != null && a.length > 0 && a[0] != null) {
                        patchPreviewSurface(a[0]);
                    }
                    try {
                        Object r = m.invoke(real, a);
                        log("ISession." + n + argBrief(a) + " -> " + brief(r));
                        return r;
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        Throwable c = ite.getCause() == null ? ite : ite.getCause();
                        log("ISession." + n + argBrief(a) + " THREW " + c);
                        throw c;
                    }
                }
            });
        } catch (Throwable t) {
            log("wrapSession failed: " + t);
            return real;
        }
    }

    /**
     * 2026-11-22（logs\206 §9）：ArcSoft HAL 的 startPreview 需要一层**合法的预览 Surface**，
     * 否则它会打 `Passing -1 file descriptor as non-@nullable AIDL ParcelFileDescriptor` →
     * `Failed to create mCaptureSession ... camera_status -10000` → tryStartCamera 恒 0。
     * 本机设置页的共享内存预览是坏的（SharedMemory 反射失败），拿不到 Surface，
     * 所以这里在 framework 侧直接补一个 dummy Surface（SurfaceTexture(0)），保证 HAL 能建会话。
     * 只影响 enrollWithOptions 的 options.surfacePreview；失败只记日志，不抛。
     */
    private static void patchPreviewSurface(Object options) {
        try {
            // 先把 options 的全部字段打出来（这是判断 HAL 到底吃哪个字段的唯一可靠依据）
            try {
                StringBuilder sb = new StringBuilder("options fields:");
                for (java.lang.reflect.Field f : options.getClass().getDeclaredFields()) {
                    if (f.isSynthetic()) continue;
                    try {
                        f.setAccessible(true);
                        Object v = f.get(options);
                        String sv;
                        if (v instanceof byte[]) sv = "bytes[" + ((byte[]) v).length + "]";
                        else sv = String.valueOf(v);
                        sb.append(" ").append(f.getName()).append("=").append(sv).append(';');
                    } catch (Throwable ignored) {
                    }
                }
                log(sb.toString());
            } catch (Throwable t) {
                log("dump options fields failed: " + t);
            }
            Object cur = XposedHelpers.getObjectField(options, "surfacePreview");
            if (cur != null) {
                log("previewSurface already present: " + cur);
                return;
            }
            if (DUMMY_SURFACE == null) {
                // 用 ImageReader 而不是 SurfaceTexture(0)：后者没有真实 BufferQueue，
                // HAL 侧会拿到 fd=-1（"Passing -1 file descriptor as non-@nullable AIDL ParcelFileDescriptor"）。
                android.media.ImageReader reader = android.media.ImageReader.newInstance(
                        640, 480, android.graphics.PixelFormat.RGBA_8888, 2);
                DUMMY_READER = reader;
                DUMMY_SURFACE = reader.getSurface();
                log("created dummy preview ImageReader+Surface for HAL: " + DUMMY_SURFACE);
            }
            XposedHelpers.setObjectField(options, "surfacePreview", DUMMY_SURFACE);
            log("patched options.surfacePreview -> dummy Surface");
            // 2026-11-22：实测 HAL 不吃 surfacePreview（仍报 "Passing -1 file descriptor"），
            // 而 options 里另一个预览字段 nativeHandlePreview 是 null ⇒ 它要的是 NativeHandle。
            // 从同一个 dummy Surface 取出 ParcelFileDescriptor，包成 NativeHandle 塞进去。
            try {
                Class<?> pfdClass = Class.forName("android.os.ParcelFileDescriptor");
                java.lang.reflect.Method fromSurface =
                        pfdClass.getDeclaredMethod("fromSurface", android.view.Surface.class);
                fromSurface.setAccessible(true);
                android.os.ParcelFileDescriptor pfd =
                        (android.os.ParcelFileDescriptor) fromSurface.invoke(null, DUMMY_SURFACE);
                if (pfd != null) {
                    java.io.FileDescriptor fd = pfd.getFileDescriptor();
                    // android.os.NativeHandle 是隐藏 API（编译期 stub 里没有），只能反射构造
                    Class<?> nhClass = Class.forName("android.os.NativeHandle");
                    Object nh = nhClass.getConstructor(
                            java.io.FileDescriptor[].class, int[].class)
                            .newInstance(new java.io.FileDescriptor[]{fd}, new int[]{0});
                    XposedHelpers.setObjectField(options, "nativeHandlePreview", nh);
                    log("patched options.nativeHandlePreview -> NativeHandle(fd=" + fd + ")");
                } else {
                    log("fromSurface returned null");
                }
            } catch (Throwable t) {
                log("nativeHandlePreview patch failed: " + t);
            }
        } catch (Throwable t) {
            log("patchPreviewSurface failed: " + t);
        }
    }

    private static String argBrief(Object[] a) {
        if (a == null || a.length == 0) return "()";
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < a.length; i++) {
            if (i > 0) sb.append(',');
            Object v = a[i];
            if (v == null) sb.append("null");
            else if (v instanceof byte[]) sb.append("bytes[").append(((byte[]) v).length).append(']');
            else if (v instanceof int[]) sb.append("ints[").append(((int[]) v).length).append(']');
            else if (v instanceof Number || v instanceof Boolean || v instanceof Character) sb.append(v);
            else if (v instanceof CharSequence) sb.append('"').append(v).append('"');
            else sb.append(v.getClass().getSimpleName());
        }
        return sb.append(')').toString();
    }

    private static Object realSession(Object aidlSession, ClassLoader cl) {
        try {
            int rawUser = (Integer) XposedHelpers.callMethod(aidlSession, "getUserId");
            // vivo 的 HIDL 路径会话常挂在 USER_NONE(-10000) 上（因为 FaceUpdateActiveUserClient
            // 被我们 drop 掉了，active user 从未切到 0）。本机只有 user 0，直接归一。
            int userId = rawUser < 0 ? 0 : rawUser;
            Object cached = SESSIONS.get(userId);
            if (cached != null) {
                // 2026-11-22：HAL 重启后旧 binder 已死，而缓存只按 userId 存 ⇒ 框架会拿到死会话，
                // generateChallenge 抛 DeadObjectException，隐私页按钮就再也回不来。
                // 这里先验活，死了就丢弃重建。
                try {
                    android.os.IBinder cb0 = (android.os.IBinder) XposedHelpers.callMethod(cached, "asBinder");
                    if (cb0 != null && cb0.isBinderAlive()) return cached;
                    log("realSession: cached session dead, recreating (userId=" + userId + ")");
                } catch (Throwable t) {
                    log("realSession: cached session check failed, recreating (" + t + ")");
                }
                SESSIONS.remove(userId);
            }

            Object handler = XposedHelpers.callMethod(aidlSession, "getHalSessionCallback");
            Class<?> serviceManager = XposedHelpers.findClass("android.os.ServiceManager", cl);
            Object binder = XposedHelpers.callStaticMethod(serviceManager, "getService",
                    "android.hardware.biometrics.face.IFace/default");
            if (binder == null) {
                log("realSession: IFace binder null");
                return null;
            }
            Class<?> stub = XposedHelpers.findClass(
                    "android.hardware.biometrics.face.IFace$Stub", cl);
            Object iface = XposedHelpers.callStaticMethod(stub, "asInterface", binder);
            if (iface == null) {
                log("realSession: iface null");
                return null;
            }
            Object session = XposedHelpers.callMethod(iface, "createSession",
                    Integer.valueOf(0), Integer.valueOf(userId), handler);
            if (session == null) {
                log("realSession: createSession returned null (userId=" + userId + ")");
                return null;
            }
            Object wrapped = wrapSession(session, cl);
            SESSIONS.put(userId, wrapped);
            log("realSession: created for userId=" + userId + " (raw=" + rawUser + ")"
                    + " ifaceVersion=" + XposedHelpers.callMethod(iface, "getInterfaceVersion"));
            return wrapped;
        } catch (Throwable t) {
            log("realSession failed: " + t);
            return null;
        }
    }

    private static void traceAll(Class<?> c) {
        for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
            final String n = m.getName();
            if (n.startsWith("$") || n.startsWith("-$$") || n.startsWith("lambda$")) continue;
            try {
                XposedBridge.hookAllMethods(c, n, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        log("S-ENTER " + c.getSimpleName() + "." + n);
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        log("S-EXIT " + n + " -> " + brief(p.getResult())
                                + (p.hasThrowable() ? " THROW " + p.getThrowable() : ""));
                    }
                });
            } catch (Throwable ignored) {
            }
        }
    }

    /** 通过 setCallback 存下的 HIDL 回调，把 challenge 主动送回去（框架只认回调，不看返回值）。 */
    private static void fireChallenge(long v) {
        Object cb = callback;
        if (cb == null) {
            log("no callback captured -> challenge " + v + " not delivered");
            return;
        }
        try {
            // onChallengeGenerated 在这个 ROM 里不是 public（getMethods() 里看不到），
            // 必须逐层翻 declaredMethods 并 setAccessible。
            for (Class<?> c = cb.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (!m.getName().toLowerCase().contains("challenge")) continue;
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length != 1) continue;
                    if (ps[0] != long.class && ps[0] != Long.class) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(cb, Long.valueOf(v));
                        log("delivered challenge " + v + " via " + c.getSimpleName() + "." + m.getName());
                        return;
                    } catch (Throwable t) {
                        log("invoke " + m.getName() + " failed: " + t);
                    }
                }
            }
            StringBuilder sb = new StringBuilder("no challenge method on " + cb.getClass().getName() + " declared:");
            for (Class<?> c = cb.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) sb.append(' ').append(m.getName());
            }
            log(sb.toString());
        } catch (Throwable t) {
            log("deliver challenge failed: " + t);
        }
    }

    private static String brief(Object v) {
        if (v == null) return "null";
        try {
            if (v.getClass().getName().endsWith("OptionalUint64")) {
                java.lang.reflect.Field f = v.getClass().getDeclaredField("value");
                f.setAccessible(true);
                return "OptionalUint64(" + f.get(v) + ")";
            }
            if (v instanceof java.util.Collection) return v.getClass().getSimpleName() + "[" + ((java.util.Collection<?>) v).size() + "]";
            String s = String.valueOf(v);
            return s.length() > 40 ? s.substring(0, 40) + "…" : s;
        } catch (Throwable t) {
            return "<" + t.getClass().getSimpleName() + ">";
        }
    }

    /** 基本类型/集合/数组给空值，其它对象类型才允许 null。 */
    private static Object defaultValue(Class<?> r, Class<?> optionalUint64) {
        if (r == void.class) return null;
        if (r == boolean.class) return Boolean.FALSE;
        if (r == int.class) return Integer.valueOf(0);
        if (r == long.class) return Long.valueOf(0L);
        if (r == byte.class) return Byte.valueOf((byte) 0);
        if (r == short.class) return Short.valueOf((short) 0);
        if (r == char.class) return Character.valueOf((char) 0);
        if (r == float.class) return Float.valueOf(0f);
        if (r == double.class) return Double.valueOf(0d);
        if (r == String.class) return "";
        if (r.isArray()) return Array.newInstance(r.getComponentType(), 0);
        if (List.class.isAssignableFrom(r)) return new ArrayList<Object>();
        if (optionalUint64 != null && optionalUint64.isAssignableFrom(r)) {
            try {
                Object o = optionalUint64.getDeclaredConstructor().newInstance();
                java.lang.reflect.Field f = optionalUint64.getDeclaredField("value");
                f.setAccessible(true);
                f.setLong(o, 0L);
                return o;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void log(String s) {
        try {
            XposedBridge.log(TAG + s);
        } catch (Throwable ignored) {
        }
        try {
            Log.i("FaceHidlProxy", s);
        } catch (Throwable ignored) {
        }
        // system_server 早期 logcat 会丢，留一份文件（见 FaceHidlBypass 里的说明）
        try {
            java.io.File f = new java.io.File("/data/system/facehidlproxy_probe.log");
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
