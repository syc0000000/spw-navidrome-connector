package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.core.Perf;
import com.nbbnbb.spw.navidrome.net.StreamServer;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.MethodHook;
import com.xuncorp.spw.workshop.api.hook.MethodHookParam;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.function.Function;

/**
 * 列表行（以及其它走 {@code AudioCover} 的界面）封面的接入。
 *
 * <p>宿主的行封面走 Coil 3：{@code DesktopAudioCoverFetcher$Factory.create(AudioCover, Options, ImageLoader)}
 * 造出取流器；取流器先读自己的磁盘缓存，未命中就调用字段 {@code readCover}
 * （一个 {@code Function2<Vri, Continuation, skia.Data>}）从音频文件里读内嵌图，再由宿主自己解码、按请求尺寸缩放、写缓存。
 *
 * <p>远程流的 {@code path} 是 http 地址，宿主读不到内嵌图，于是显示占位图。这里用官方 Hook API
 * 只挂 <b>一个公开、非 suspend</b> 的方法 {@code Factory.create}：当请求的 {@code AudioCover} 属于本插件的曲目时，
 * 把返回取流器的 {@code readCover} 换成我们的 lambda，直接把封面字节交给宿主——<b>解码、缩放、缓存写入、
 * 负缓存处理全部仍由宿主完成</b>，插件不碰宿主的缓存文件，也不改 UI。
 *
 * <p>Hook 必须在插件 {@code start()} 线程注册（宿主约定）；回调里只做内存/磁盘读与短超时取图，绝不抛异常。
 */
public final class HostCoverHook {

    private static final String TAG = "cover-hook";
    private static final String CLS_FACTORY = "com.xuncorp.voxzen.image.DesktopAudioCoverFetcher$Factory";
    private static final String CLS_AUDIO_COVER = "com.xuncorp.voxzen.image.AudioCover";
    private static final String CLS_OPTIONS = "coil3.request.Options";
    private static final String CLS_IMAGE_LOADER = "coil3.ImageLoader";

    private static volatile HookHandle handle;
    /** songId → 封面字节（由 Sync 提供；未就绪时返回 null）。 */
    private static volatile Function<String, byte[]> coverBytes;

    private HostCoverHook() {}

    /** 在插件 start() 线程调用：注册 Hook（幂等）。返回一行中文摘要。 */
    public static synchronized String install(Function<String, byte[]> coverProvider) {
        coverBytes = coverProvider;
        if (handle != null) return "行封面 Hook 已注册";
        if (!WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            return "未授予「允许修改应用行为与界面」，行封面保持占位图";
        }
        try {
            handle = WorkshopApi.hookRegistrar()
                    .hookMethod(
                            CLS_FACTORY,
                            "create",
                            List.of(CLS_AUDIO_COVER, CLS_OPTIONS, CLS_IMAGE_LOADER),
                            new MethodHook(100) {
                                @Override
                                public void after(MethodHookParam param) {
                                    try {
                                        onCreate(param);
                                    } catch (Throwable t) {
                                        Log.d(TAG, "行封面补图失败（忽略）：" + t);
                                    }
                                }
                            });
            Log.i(TAG, "已注册行封面 Hook：" + CLS_FACTORY + "#create");
            return "已注册行封面 Hook";
        } catch (Throwable t) {
            String why = "行封面 Hook 注册失败：" + HostDb.brief(t);
            Log.w(TAG, why, t);
            return why;
        }
    }

    public static synchronized void uninstall() {
        HookHandle h = handle;
        handle = null;
        if (h != null) {
            try {
                h.unhook();
            } catch (Throwable t) {
                Log.w(TAG, "移除行封面 Hook 失败：" + HostDb.brief(t));
            }
        }
    }

    /** Hook 是否已注册。 */
    public static boolean installed() {
        return handle != null;
    }

    // ------------------------------------------------------------------ Hook 回调（宿主 Coil 线程）

    private static void onCreate(MethodHookParam param) throws Exception {
        long t0 = System.nanoTime();
        Object[] args = param.getArgs();
        if (args == null || args.length < 1 || args[0] == null) return;
        Object fetcher = param.getResult();
        if (fetcher == null) return;

        String songId = oursSongId(pathOf(args[0]));
        if (songId == null) {
            Perf.record("cover-hook", "非本插件曲目", System.nanoTime() - t0);
            return;
        }

        Field readCover = fetcher.getClass().getDeclaredField("readCover");
        setField(fetcher, readCover, coverReader(fetcher.getClass().getClassLoader(), songId));
        Perf.record("cover-hook", "接管 " + songId, System.nanoTime() - t0);
        Log.d(TAG, "已为 " + songId + " 接管行封面读取");
    }

    /** 我们的 readCover：返回 skia Data（宿主据此解码缩放）；没有图就返回 null（宿主按无封面处理）。 */
    private static Object coverReader(ClassLoader loader, String songId) {
        Class<?> function2 = load(loader, "kotlin.jvm.functions.Function2");
        if (function2 == null) return null;
        return Proxy.newProxyInstance(loader, new Class<?>[] {function2}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "equals":
                    return args != null && args.length > 0 && proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "spw-navidrome-readCover";
                case "invoke":
                    break;
                default:
                    return null;
            }
            long t0 = System.nanoTime();
            try {
                Object data = skiaData(loader, songId);
                Perf.record("row-cover", songId + (data == null ? " 无图" : ""), System.nanoTime() - t0);
                return data;
            } catch (Throwable t) {
                Log.d(TAG, "行封面读取失败（" + songId + "）：" + t);
                return null;
            }
        });
    }

    private static Object skiaData(ClassLoader loader, String songId) throws Exception {
        Function<String, byte[]> provider = coverBytes;
        if (provider == null) return null;
        byte[] bytes = provider.apply(songId);
        if (bytes == null || bytes.length == 0) return null;
        Class<?> dataCls = load(loader, "org.jetbrains.skia.Data");
        if (dataCls == null) return null;
        Object companion = dataCls.getField("Companion").get(null);
        Method make = companion.getClass().getMethod("makeFromBytes", byte[].class, int.class, int.class);
        make.setAccessible(true);
        return make.invoke(companion, bytes, 0, bytes.length);
    }

    // ------------------------------------------------------------------ 形状解析

    /** AudioCover → Vri → 路径字符串（成员名被混淆，按形状找）。 */
    private static String pathOf(Object audioCover) throws Exception {
        Method getVri = null;
        for (Method m : audioCover.getClass().getMethods()) {
            if (m.getParameterCount() == 0 && m.getName().startsWith("getVri")) {
                getVri = m;
                break;
            }
        }
        if (getVri == null) return null;
        Object vri = getVri.invoke(audioCover);
        if (vri == null) return null;
        for (Method m : vri.getClass().getMethods()) {
            if (m.getParameterCount() != 0 || m.getReturnType() != String.class) continue;
            if ("toString".equals(m.getName())) continue;
            Object value = m.invoke(vri);
            if (value instanceof String s && !s.isEmpty()) return s;
        }
        return null;
    }

    /** 只认本插件当前会话的回环流地址。 */
    private static String oursSongId(String path) {
        StreamServer server = StreamServer.get();
        String base = server == null ? null : server.baseUrl();
        if (base == null || path == null || !path.startsWith(base + "/nd/")) return null;
        String id = path.substring((base + "/nd/").length());
        return id.isEmpty() || id.contains("/") ? null : id;
    }

    private static void setField(Object owner, Field field, Object value) throws Exception {
        try {
            field.setAccessible(true);
            field.set(owner, value);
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
        put.invoke(unsafe, owner, offset.invoke(unsafe, field), value);
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable t) {
            return null;
        }
    }
}
