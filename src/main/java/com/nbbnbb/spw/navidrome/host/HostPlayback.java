package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.MethodHook;
import com.xuncorp.spw.workshop.api.hook.MethodHookParam;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * 让宿主原生播放 {@code http://} 路径的装配。
 *
 * <p>宿主自带 {@code com.xuncorp.voxzen.cast.HttpRangeStreamInterceptor}：命中条件只是
 * 「位置的 scheme 是 http(s)」，它再用 {@code HttpRangeBassStream} 开可拖动的流。但桌面构建的播放器
 * 拦截器清单里默认只有 WAV/DTS 拦截器，所以要把宿主自己的这个拦截器实例补进清单。
 *
 * <p><b>装配方式（官方方法 Hook，零轮询）</b>：拦截器清单唯一存放处是
 * {@code PiscesPlayer$Properties} 里那个 {@code List<BassStreamInterceptor>} 字段，而宿主每次建播放器前都会调
 * {@code PlaybackService.onGetPlayerInitProperties()} 造这份 Properties。于是挂两个公开方法：
 *
 * <ol>
 *   <li>{@code onGetPlayerInitProperties()}（无参，返回 Properties）——在它返回后把我们的实例补进清单，
 *       <b>播放器还没构造</b>，所以不存在「清单被重建清掉」的窗口；</li>
 *   <li>{@code onPlayerSet(PiscesPlayer)}——播放器就位后再兜一次，覆盖从 Properties 之外拿到清单的路径。</li>
 * </ol>
 *
 * <p>Hook 只覆盖<b>之后</b>新建的播放器；插件启动时已经存在的那个播放器由 {@link #arm()} 一次性补齐。
 * 两个 Hook 都注册失败（或没授予 class-transform）时，{@link #hooked()} 为 false，调用方退回周期保活。
 *
 * <p>回调纪律：在宿主线程上跑，只做有界反射，绝不抛异常、绝不 IO。
 */
public final class HostPlayback {

    private static final String TAG = "playback";
    private static final String CLS_CONTROLLER = "com.xuncorp.voxzen.service.PlaybackController";
    private static final String CLS_SERVICE = "com.xuncorp.voxzen.service.PlaybackService";
    private static final String CLS_PLAYER = "com.xuncorp.pisces.PiscesPlayer";
    private static final String CLS_INTERCEPTOR = "com.xuncorp.pisces.bass.BassStreamInterceptor";
    private static final String CLS_HTTP_INTERCEPTOR = "com.xuncorp.voxzen.cast.HttpRangeStreamInterceptor";
    private static final String CLS_PROPERTIES = "com.xuncorp.pisces.PiscesPlayer$Properties";
    private static final int MAX_DEPTH = 3;

    /** 我们的拦截器实例 + 它实现的宿主接口（按宿主类加载器解析）。 */
    private record Rig(Class<?> iface, Object instance) {}

    private static volatile Object installed;
    private static volatile HookHandle propsHook;
    private static volatile HookHandle playerHook;

    private HostPlayback() {}

    // ------------------------------------------------------------------ Hook 注册（插件 start() 线程）

    /** 注册两个官方方法 Hook（幂等）。返回一行中文摘要。 */
    public static synchronized String install() {
        if (propsHook != null && playerHook != null) return "播放拦截器 Hook 已注册";
        if (!WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            return "未授予「允许修改应用行为与界面」，播放拦截器退回周期保活";
        }
        List<String> notes = new ArrayList<>();
        if (propsHook == null) {
            try {
                propsHook = WorkshopApi.hookRegistrar()
                        .hookMethod(
                                CLS_SERVICE,
                                "onGetPlayerInitProperties",
                                List.of(),
                                new MethodHook(100) {
                                    @Override
                                    public void after(MethodHookParam param) {
                                        try {
                                            Object props = param.getResult();
                                            if (props == null) return;
                                            List<String> patched = new ArrayList<>();
                                            patchProperties(props, rig(loaderOf(props)), patched);
                                            if (!patched.isEmpty()) {
                                                Log.i(TAG, "播放器初始化：拦截器补入 " + patched);
                                            }
                                        } catch (Throwable t) {
                                            Log.d(TAG, "补 Properties 拦截器清单失败（忽略）：" + t);
                                        }
                                    }
                                });
                notes.add("onGetPlayerInitProperties");
            } catch (Throwable t) {
                notes.add("onGetPlayerInitProperties 注册失败：" + HostDb.brief(t));
            }
        }
        if (playerHook == null) {
            try {
                playerHook = WorkshopApi.hookRegistrar()
                        .hookMethod(
                                CLS_SERVICE,
                                "onPlayerSet",
                                List.of(CLS_PLAYER),
                                new MethodHook(100) {
                                    @Override
                                    public void after(MethodHookParam param) {
                                        try {
                                            Object[] args = param.getArgs();
                                            if (args == null || args.length == 0 || args[0] == null) return;
                                            String summary = patchPlayer(args[0]);
                                            if (summary != null) Log.i(TAG, "播放器就位：" + summary);
                                        } catch (Throwable t) {
                                            Log.d(TAG, "补播放器拦截器清单失败（忽略）：" + t);
                                        }
                                    }
                                });
                notes.add("onPlayerSet");
            } catch (Throwable t) {
                notes.add("onPlayerSet 注册失败：" + HostDb.brief(t));
            }
        }
        String summary = "播放拦截器 Hook：" + String.join("，", notes);
        Log.i(TAG, summary);
        return summary;
    }

    /** 两个 Hook 是否都注册成功（否则调用方应保留周期保活）。 */
    public static boolean hooked() {
        return propsHook != null && playerHook != null;
    }

    /** 停用插件时调用：摘 Hook、丢弃拦截器实例。 */
    public static synchronized void uninstall() {
        HookHandle a = propsHook;
        HookHandle b = playerHook;
        propsHook = null;
        playerHook = null;
        installed = null;
        for (HookHandle h : new HookHandle[] {a, b}) {
            if (h == null) continue;
            try {
                h.unhook();
            } catch (Throwable t) {
                Log.w(TAG, "移除播放拦截器 Hook 失败：" + HostDb.brief(t));
            }
        }
    }

    /** 兼容旧调用点：停用时不再持有宿主拦截器实例。 */
    public static synchronized void disarm() {
        installed = null;
    }

    // ------------------------------------------------------------------ 一次性补齐当前播放器

    /** 给「插件启动时就已经存在」的播放器补齐清单（Hook 只管之后新建的）。返回中文摘要。 */
    public static synchronized String arm() {
        try {
            Object controller = HostDb.staticInstance(CLS_CONTROLLER);
            if (controller == null) return "取不到 PlaybackController";
            Object service = staticFieldByType(controller, CLS_SERVICE, "service");
            if (service == null) return "取不到 PlaybackService";
            Object player = HostDb.callNoArg(service, "getPlayer");
            if (player == null) return "播放器尚未创建（稍后重试）";
            String summary = patchPlayer(player);
            return summary == null ? "当前播放器的拦截器清单无需补齐" : summary;
        } catch (Throwable t) {
            String why = "装配失败：" + HostDb.brief(t);
            Log.w(TAG, why, t);
            return why;
        }
    }

    /** 给一个播放器实例补齐清单（自身字段 + 可达对象图，有界）。返回补入摘要；无需补入时返回 null。 */
    private static String patchPlayer(Object player) {
        ClassLoader loader = loaderOf(player);
        Rig rig = rig(loader);
        if (rig == null) return "宿主没有 BassStreamInterceptor / HttpRangeStreamInterceptor";
        Class<?> propsCls = load(loader, CLS_PROPERTIES);

        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<String> patched = new ArrayList<>();
        List<String> present = new ArrayList<>();
        scan(player, 0, seen, rig, propsCls, patched, present);

        if (!patched.isEmpty()) {
            String summary = "HTTP 取流拦截器装配：补入 " + patched.size() + " 处清单 → " + patched;
            Log.i(TAG, summary);
            return summary;
        }
        if (!present.isEmpty()) {
            Log.d(TAG, "HTTP 取流拦截器已在 " + present.size() + " 处清单中");
        } else {
            // 播放器自身不持有拦截器清单：清单在 PiscesPlayer$Properties 里，由 onGetPlayerInitProperties 的 Hook 补齐
            Log.d(TAG, "播放器对象图里没有拦截器清单（清单在 Properties 里，已由 Hook 补齐）");
        }
        return null;
    }

    // ------------------------------------------------------------------ 补清单

    private static void patchProperties(Object props, Rig rig, List<String> patched) {
        if (props == null || rig == null) return;
        for (Class<?> c = props.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!List.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                appendToInterceptorList(props, f, rig, patched);
            }
        }
    }

    private static void scan(
            Object owner,
            int depth,
            Set<Object> seen,
            Rig rig,
            Class<?> propsCls,
            List<String> patched,
            List<String> present) {
        if (owner == null || depth > MAX_DEPTH || seen.contains(owner)) return;
        seen.add(owner);
        for (Class<?> c = owner.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> type = f.getType();
                if (type.isPrimitive() || type.isArray() || type.isEnum()) continue;
                String typeName = type.getName();
                if (typeName.startsWith("java.") || typeName.startsWith("kotlin.")) continue;
                try {
                    f.setAccessible(true);
                } catch (Throwable ignored) {
                    continue;
                }
                if (List.class.isAssignableFrom(type)) {
                    appendToInterceptorList(owner, f, rig, patched, present);
                    continue;
                }
                Object value;
                try {
                    value = f.get(owner);
                } catch (Throwable t) {
                    continue;
                }
                if (value == null) continue;
                if (propsCls != null && propsCls.isInstance(value)) {
                    patchProperties(value, rig, patched);
                    continue;
                }
                if (depth < MAX_DEPTH) {
                    scan(value, depth + 1, seen, rig, propsCls, patched, present);
                }
            }
        }
    }

    private static void appendToInterceptorList(Object owner, Field f, Rig rig, List<String> patched) {
        appendToInterceptorList(owner, f, rig, patched, null);
    }

    /** 这个 List 字段是不是「拦截器清单」；是的话补进我们的实例（已存在则只记一笔，不动）。 */
    private static void appendToInterceptorList(
            Object owner, Field f, Rig rig, List<String> patched, List<String> present) {
        if (rig == null) return;
        String label = owner.getClass().getSimpleName() + "#" + f.getName();
        try {
            Object value = f.get(owner);
            if (!(value instanceof List<?> list)) return;
            if (!looksLikeInterceptorList(f, list, rig.iface())) return;
            for (Object o : list) {
                if (o == rig.instance()) {
                    if (present != null) present.add(label);
                    return;
                }
            }
            // 清单很可能与播放器共享同一个 List 实例：能原地 add 就不必写字段（final 字段写起来要动 Unsafe）
            try {
                @SuppressWarnings("unchecked")
                List<Object> mutable = (List<Object>) list;
                mutable.add(rig.instance());
            } catch (Throwable notMutable) {
                List<Object> copy = new ArrayList<>(list);
                copy.add(rig.instance());
                setField(owner, f, copy);
            }
            patched.add(label);
        } catch (Throwable t) {
            Log.w(TAG, "补拦截器清单失败（" + label + "）：" + HostDb.brief(t));
        }
    }

    private static boolean looksLikeInterceptorList(Field f, List<?> list, Class<?> iface) {
        Type generic = f.getGenericType();
        if (generic instanceof ParameterizedType pt) {
            Type[] args = pt.getActualTypeArguments();
            if (args.length == 1) {
                Type arg = args[0];
                if (arg instanceof WildcardType wt) {
                    for (Type upper : wt.getUpperBounds()) {
                        if (upper instanceof Class<?> cls && iface.isAssignableFrom(cls)) return true;
                    }
                } else if (arg instanceof Class<?> cls && iface.isAssignableFrom(cls)) {
                    return true;
                }
            }
        }
        if (list.isEmpty()) return false;
        for (Object o : list) {
            if (!iface.isInstance(o)) return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ 工具

    /** 按宿主类加载器拿到「我们的拦截器实例」；拿不到返回 null。 */
    private static Rig rig(ClassLoader loader) {
        if (loader == null) return null;
        try {
            Class<?> iface = Class.forName(CLS_INTERCEPTOR, false, loader);
            Class<?> http = Class.forName(CLS_HTTP_INTERCEPTOR, false, loader);
            Object cached = installed;
            if (cached != null && iface.isInstance(cached)) return new Rig(iface, cached);
            Object created = http.getDeclaredConstructor().newInstance();
            installed = created;
            return new Rig(iface, created);
        } catch (Throwable t) {
            Log.w(TAG, "创建 HTTP 取流拦截器失败：" + HostDb.brief(t));
            return null;
        }
    }

    private static ClassLoader loaderOf(Object o) {
        try {
            return o == null ? null : o.getClass().getClassLoader();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setField(Object owner, Field f, Object value) throws Exception {
        try {
            f.setAccessible(true);
            f.set(owner, value);
            return;
        } catch (Throwable reflectionFailed) {
            // final 实例字段在个别运行时会被拒；退到 Unsafe
        }
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeCls.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method offset = unsafeCls.getMethod("objectFieldOffset", Field.class);
        Method put = unsafeCls.getMethod("putObject", Object.class, long.class, Object.class);
        put.invoke(unsafe, owner, offset.invoke(unsafe, f), value);
    }

    private static Object staticFieldByType(Object owner, String typeName, String fallbackName) {
        for (Class<?> c = owner.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                if (!typeName.equals(f.getType().getName()) && !fallbackName.equals(f.getName())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v != null) return v;
                } catch (Throwable ignored) {
                    // 继续找
                }
            }
        }
        return null;
    }
}
