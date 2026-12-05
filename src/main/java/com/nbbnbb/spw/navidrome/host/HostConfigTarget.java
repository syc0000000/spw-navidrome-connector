package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 解析宿主「模组配置页」那个 Composable 的<b>调用点</b>，供官方 UI Hook 使用。
 *
 * <p>宿主把配置页混淆进了 {@code androidx.compose.ui} 包（类名、方法名都是单字符），但两样东西没被混淆：
 * <ul>
 *   <li>路由类型 {@code com.xuncorp.voxzen.ui.navigation.ScreenRoute$ModConfigContent}（带 {@code getPluginId()}）；</li>
 *   <li>调用它的宿主类 {@code ComposableSingletons$AppNavigation_desktopKt}（Compose 的 lambda 单例类）。</li>
 * </ul>
 *
 * <p>官方 {@code afterComposable(宿主类, 方法名, 调用方类, 参数类型, 优先级, hook)} 是<b>按调用点</b>织入的，
 * 所以必须给出真实的「宿主类 + 方法名 + 调用方类」。这里直接读调用方类的常量池，
 * 找出唯一一条描述符形如
 * {@code (L<路由>;L<ViewModel>;Landroidx/compose/runtime/Composer;II)V} 的方法引用，
 * 反推出被混淆的宿主类名、方法名与参数类型——不写死任何混淆名，宿主换版本也能自适配。
 */
public final class HostConfigTarget {

    private static final String TAG = "config-target";
    private static final String CALLER = "com.xuncorp.voxzen.ui.navigation.ComposableSingletons$AppNavigation_desktopKt";
    private static final String ROUTE = "com.xuncorp.voxzen.ui.navigation.ScreenRoute$ModConfigContent";
    private static final String COMPOSER = "androidx.compose.runtime.Composer";
    private static final String TAIL = "Landroidx/compose/runtime/Composer;II)V";

    /** 解析结果：Hook 注册需要的全部信息。 */
    public record Target(
            String ownerClass, String methodName, List<String> paramTypes, String callerClass, Class<?> routeClass, Method pluginId) {}

    private HostConfigTarget() {}

    /** 解析失败时抛异常，调用方据此退回宿主自带配置页。 */
    public static Target resolve(ClassLoader loader) throws Exception {
        byte[] bytes = readClass(loader, CALLER);
        Pool pool = new Pool(bytes);
        String head = "(L" + ROUTE.replace('.', '/') + ";L";

        String owner = null;
        String name = null;
        String desc = null;
        int hits = 0;
        for (int i = 0; i < pool.size(); i++) {
            int[] ref = pool.methodRef(i);
            if (ref == null) continue;
            int[] nat = pool.nameAndType(ref[1]);
            if (nat == null) continue;
            String cls = pool.utf8(pool.classNameIndex(ref[0]));
            String mName = pool.utf8(nat[0]);
            String mDesc = pool.utf8(nat[1]);
            if (cls == null || mName == null || mDesc == null) continue;
            if (!mDesc.startsWith(head) || !mDesc.endsWith(TAIL)) continue;
            if (CALLER.replace('.', '/').equals(cls)) continue;
            hits++;
            if (owner == null) {
                owner = cls.replace('/', '.');
                name = mName;
                desc = mDesc;
            }
        }
        if (owner == null) throw new IllegalStateException("调用方类里找不到配置页 Composable 的调用点");
        if (hits > 1) Log.w(TAG, "配置页 Composable 有 " + hits + " 处调用点，取第一处：" + owner + "#" + name);

        List<String> params = parseParams(desc);
        List<String> hookParams = new ArrayList<>();
        for (String p : params) {
            if (COMPOSER.equals(p)) break;
            hookParams.add(p);
        }
        if (hookParams.isEmpty()) throw new IllegalStateException("配置页 Composable 参数异常：" + desc);

        Class<?> routeClass = Class.forName(ROUTE, false, loader);
        Class<?> ownerClass = Class.forName(owner, false, loader);
        List<Class<?>> signature = new ArrayList<>();
        for (String p : params) signature.add(typeOf(loader, p));
        Method target = ownerClass.getDeclaredMethod(name, signature.toArray(new Class<?>[0]));
        if (target.getReturnType() != void.class) {
            throw new IllegalStateException("配置页 Composable 返回值不是 void：" + target);
        }
        Method pluginId = routeClass.getMethod("getPluginId");

        Log.i(TAG, "配置页调用点：" + owner + "#" + name + desc + "（调用方 " + CALLER + "）");
        return new Target(owner, name, List.copyOf(hookParams), CALLER, routeClass, pluginId);
    }

    // ------------------------------------------------------------------ 描述符

    private static List<String> parseParams(String desc) {
        List<String> out = new ArrayList<>();
        int i = 1;
        while (i < desc.length() && desc.charAt(i) != ')') {
            char c = desc.charAt(i);
            if (c == 'L') {
                int end = desc.indexOf(';', i);
                out.add(desc.substring(i + 1, end).replace('/', '.'));
                i = end + 1;
            } else if (c == '[') {
                int start = i;
                while (i < desc.length() && desc.charAt(i) == '[') i++;
                if (desc.charAt(i) == 'L') {
                    i = desc.indexOf(';', i) + 1;
                } else {
                    i++;
                }
                out.add(desc.substring(start, i).replace('/', '.'));
            } else {
                out.add(String.valueOf(c));
                i++;
            }
        }
        return out;
    }

    private static Class<?> typeOf(ClassLoader loader, String name) throws Exception {
        return switch (name) {
            case "I" -> int.class;
            case "Z" -> boolean.class;
            case "J" -> long.class;
            case "F" -> float.class;
            case "D" -> double.class;
            case "B" -> byte.class;
            case "C" -> char.class;
            case "S" -> short.class;
            case "V" -> void.class;
            default -> Class.forName(name, false, loader);
        };
    }

    // ------------------------------------------------------------------ 读类文件

    private static byte[] readClass(ClassLoader loader, String className) throws Exception {
        String path = className.replace('.', '/') + ".class";
        try (InputStream in = loader.getResourceAsStream(path)) {
            if (in != null) return in.readAllBytes();
        }
        Class<?> cls = Class.forName(className, false, loader);
        var source = cls.getProtectionDomain().getCodeSource();
        if (source != null && source.getLocation() != null) {
            File file = new File(source.getLocation().toURI());
            if (file.isFile()) {
                try (ZipFile zip = new ZipFile(file)) {
                    ZipEntry entry = zip.getEntry(path);
                    if (entry != null) {
                        try (InputStream in = zip.getInputStream(entry)) {
                            return in.readAllBytes();
                        }
                    }
                }
            }
        }
        throw new IllegalStateException("读不到宿主类文件：" + className);
    }

    /** 只解析常量池：够用来找「哪个类调了哪个方法」。 */
    private static final class Pool {
        private static final int UTF8 = 1;
        private static final int CLASS = 7;
        private static final int METHODREF = 10;
        private static final int NAME_AND_TYPE = 12;

        private final byte[] d;
        private final Object[] cp;
        private final int[] tags;
        private final int count;

        Pool(byte[] data) {
            this.d = data;
            if (data.length < 10 || (data[0] & 0xFF) != 0xCA || (data[1] & 0xFF) != 0xFE) {
                throw new IllegalArgumentException("不是 class 文件");
            }
            int p = 8;
            this.count = u2(p);
            p += 2;
            this.cp = new Object[count];
            this.tags = new int[count];
            int i = 1;
            while (i < count) {
                int tag = data[p++] & 0xFF;
                tags[i] = tag;
                switch (tag) {
                    case UTF8 -> {
                        int len = u2(p);
                        p += 2;
                        cp[i] = new String(data, p, len, java.nio.charset.StandardCharsets.UTF_8);
                        p += len;
                    }
                    case CLASS, 8, 16, 19, 20 -> {
                        cp[i] = new int[] {u2(p)};
                        p += 2;
                    }
                    case 3, 4 -> p += 4;
                    case 5, 6 -> {
                        p += 8;
                        i++;
                    }
                    case 9, 10, 11, 17, 18, NAME_AND_TYPE -> {
                        cp[i] = new int[] {u2(p), u2(p + 2)};
                        p += 4;
                    }
                    case 15 -> p += 3;
                    default -> throw new IllegalArgumentException("未知的常量池 tag " + tag);
                }
                i++;
            }
        }

        int size() {
            return count;
        }

        /** 第 i 项是方法引用时返回 {classIndex, nameAndTypeIndex}，否则 null。 */
        int[] methodRef(int i) {
            return tags[i] == METHODREF ? (int[]) cp[i] : null;
        }

        int classNameIndex(int classInfoIndex) {
            return tags[classInfoIndex] == CLASS ? ((int[]) cp[classInfoIndex])[0] : -1;
        }

        int[] nameAndType(int natIndex) {
            return tags[natIndex] == NAME_AND_TYPE ? (int[]) cp[natIndex] : null;
        }

        String utf8(int index) {
            if (index < 0 || index >= count) return null;
            Object o = cp[index];
            return o instanceof String s ? s : null;
        }

        private int u2(int p) {
            return ((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF);
        }
    }
}
