package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.HostWorker;
import com.nbbnbb.spw.navidrome.core.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipFile;

/**
 * 宿主曲库（Room）读写桥。
 *
 * <p><b>为什么必须走宿主自己的连接</b>：宿主用的是 Room KMP + {@code androidx.sqlite} 直连驱动，
 * 失效追踪靠 <b>TEMP 触发器</b>把变更写进 {@code room_table_modification_log}，而 TEMP 对象绑定在创建它的
 * 那条连接上。外部 JDBC 是另一条连接 ⇒ 触发器不响 ⇒ 宿主 UI 的 Flow 不重新发射，写进去的行要重启才看得见。
 * 所以这里优先用 {@code RoomDatabase.useConnection(false, block, continuation)} 拿池连接，
 * 退而求其次用宿主的 {@code SQLiteDriver} 自己开一条连接并显式装配失效追踪。
 *
 * <p>实现思路参考 FUFUTPR/spw-netease-plugin 的 host/HostSqlBridge（MIT），按本插件需要重写。
 */
public final class HostDb {

    private static final String TAG = "db";
    private static final String CLS_DB = "com.xuncorp.voxzen.data.AppDatabase";
    private static final String CLS_FUNCTION2 = "kotlin.jvm.functions.Function2";
    private static final String CLS_CONTINUATION = "kotlin.coroutines.Continuation";
    private static final String CLS_EMPTY_CONTEXT = "kotlin.coroutines.EmptyCoroutineContext";
    private static final String CLS_UNIT = "kotlin.Unit";
    private static final String CLS_INTRINSICS = "kotlin.coroutines.intrinsics.IntrinsicsKt";
    private static final String CLS_RESULT_FAILURE = "kotlin.Result$Failure";

    /** 已知宿主版本里持有 AppDatabase 的混淆类（按形状取，不认成员名）。 */
    private static final String[] DB_HOLDER_CANDIDATES = {
        "com.xuncorp.voxzen.data.\u058f",
        "com.xuncorp.voxzen.data.\u0781",
        "com.xuncorp.voxzen.data.\u0560",
        "androidx.compose.ui.\u0daa",
        "com.xuncorp.voxzen.data.\u052f",
        "androidx.compose.ui.\u0c61",
        "androidx.compose.ui.\u047c",
    };

    private static final long POOL_WAIT_MS = 20_000L;
    private static final long BLOCK_GRACE_MS = 5_000L;
    private static final long TOTAL_WAIT_MS = 60_000L;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private static volatile Object database;
    private static volatile String lastBackup;

    private HostDb() {}

    // ------------------------------------------------------------------ 对外接口

    /** 一条 SQL 跑在某个连接上的最小抽象。 */
    public interface Sql {
        void exec(String sql, Object... args) throws Exception;

        /** 写语句并返回影响行数（0 表示没写进去，调用方必须当失败看）。 */
        int execUpdate(String sql, Object... args) throws Exception;

        void query(String sql, Object[] args, RowReader reader) throws Exception;

        long queryLong(String sql, Object... args) throws Exception;

        List<String> queryStrings(String sql, Object... args) throws Exception;
    }

    public interface Stmt {
        int columnCount();

        boolean isNull(int column);

        long getLong(int column);

        double getDouble(int column);

        String getText(int column);
    }

    public interface RowReader {
        void row(Stmt stmt) throws Exception;
    }

    public interface HostTask<T> {
        T run(Sql sql) throws Exception;
    }

    /** 数据失败（SQL 被拒 / 约束不通过）：必须中止本轮，绝不能换条连接把同一批语句重跑一遍。 */
    public static final class TaskFailure extends RuntimeException {
        public TaskFailure(Throwable cause) {
            super(cause);
        }
    }

    /** 宿主曲库文件路径。 */
    public static Path dbPath() {
        String appData = System.getenv("APPDATA");
        if (appData != null && !appData.isBlank()) {
            return Path.of(appData, "Salt Player for Windows", "spw.db");
        }
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".config", "Salt Player for Windows", "sp.db");
    }

    public static boolean available() {
        Path db = dbPath();
        return Files.isRegularFile(db) && Files.isWritable(db);
    }

    /**
     * 在宿主连接上执行任务。调用方通常在后台线程；这里投递到唯一宿主交互线程并等待结果。
     *
     * @param transactional 是否需要事务（写库必须 true）
     * @return 任务返回值；宿主通路不可用时返回 null（调用方据此降级）
     */
    public static <T> T onHost(HostTask<T> task, boolean transactional) throws Exception {
        if (task == null) return null;
        if (HostWorker.get().isOnWorkerThread()) {
            return runOnWorker(task, transactional);
        }
        AtomicReference<T> out = new AtomicReference<>();
        AtomicReference<Throwable> err = new AtomicReference<>();
        Runnable job = () -> {
            try {
                out.set(runOnWorker(task, transactional));
            } catch (Throwable t) {
                err.set(t);
            }
        };
        if (!HostWorker.get().submitAndAwait(job, TOTAL_WAIT_MS)) {
            throw new TaskFailure(new CancellationException("宿主交互线程未就绪或超时，本次写库中止"));
        }
        if (err.get() != null) {
            Throwable t = err.get();
            if (t instanceof Exception e) throw e;
            throw new TaskFailure(t);
        }
        return out.get();
    }

    /** 写前备份宿主曲库（spw.db + WAL/SHM），每次进程最多备份一次。 */
    public static synchronized String backupOnce(Path dataDir, String why) {
        if (lastBackup != null) return lastBackup;
        Path db = dbPath();
        if (!Files.isRegularFile(db)) return null;
        try {
            Path root = Files.createDirectories(dataDir.resolve("db-backup"));
            String name = LocalDateTime.now().format(STAMP) + "-" + why;
            Path dir = Files.createDirectories(root.resolve(name));
            for (String suffix : new String[] {"", "-wal", "-shm"}) {
                Path src = db.resolveSibling(db.getFileName() + suffix);
                if (Files.isRegularFile(src)) {
                    Files.copy(src, dir.resolve(src.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            lastBackup = name;
            Log.i(TAG, "已备份宿主曲库 → " + dir);
            return name;
        } catch (Throwable t) {
            Log.w(TAG, "备份宿主曲库失败（继续）：" + brief(t));
            return null;
        }
    }

    // ------------------------------------------------------------------ worker 内

    private static <T> T runOnWorker(HostTask<T> task, boolean transactional) throws Exception {
        Object db = resolveDatabase();
        if (db == null) {
            Log.w(TAG, "取不到宿主 AppDatabase 实例（已知锚点与 data 包扫描都失败）");
            return null;
        }
        Outcome<T> viaPool;
        try {
            viaPool = poolRoute(db, task, transactional);
        } catch (TaskFailure dataFailure) {
            throw dataFailure;
        } catch (Throwable t) {
            Log.w(TAG, "池通路异常（换自带连接）：" + brief(t));
            viaPool = null;
        }
        if (viaPool != null && viaPool.ok) {
            refreshInvalidation(db);
            return viaPool.value;
        }
        Log.w(TAG, "池通路不可用：" + (viaPool == null ? "异常" : viaPool.why));

        Outcome<T> viaOwn;
        try {
            viaOwn = ownRoute(db, task, transactional);
        } catch (TaskFailure dataFailure) {
            throw dataFailure;
        } catch (Throwable t) {
            Log.w(TAG, "自带连接通路异常：" + brief(t));
            viaOwn = null;
        }
        if (viaOwn != null && viaOwn.ok) {
            Log.w(TAG, "本轮未走宿主池连接（走自带连接）；宿主界面理论上仍会刷新，若未刷新请重启宿主");
            refreshInvalidation(db);
            return viaOwn.value;
        }
        Log.w(TAG, "自带连接通路也不可用：" + (viaOwn == null ? "异常" : viaOwn.why));
        return null;
    }

    // ------------------------------------------------------------------ 通路 1：池连接

    private static <T> Outcome<T> poolRoute(Object db, HostTask<T> task, boolean transactional) throws Exception {
        Class<?> f2 = load(CLS_FUNCTION2, db);
        Class<?> cont = load(CLS_CONTINUATION, db);
        if (f2 == null || cont == null) return Outcome.fail("宿主缺少 kotlin 函数/续体类型");
        Method use = findUseConnection(db.getClass(), f2, cont);
        if (use == null) return Outcome.fail("RoomDatabase 上没有 useConnection(boolean,Function2,Continuation)");

        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean ran = new AtomicBoolean(false);
        CountDownLatch finished = new CountDownLatch(1);
        CountDownLatch blockDone = new CountDownLatch(1);

        Object block = Proxy.newProxyInstance(
                classLoaderOf(db),
                new Class<?>[] {f2},
                (proxy, method, args) -> {
                    if (isObjectMethod(method, proxy, args)) return objectMethod(method, proxy, args);
                    if (ran.compareAndSet(false, true)) {
                        try {
                            Object transactor = args != null && args.length > 0 ? args[0] : null;
                            Object conn = rawConnection(transactor);
                            if (conn == null) {
                                throw new IllegalStateException("取不到原生连接（Transactor 上没有返回 SQLiteConnection 的无参方法）");
                            }
                            HostSql sql = new HostSql(conn);
                            result.set(runTask(sql, conn, task, transactional));
                        } catch (Throwable t) {
                            failure.set(t);
                        } finally {
                            blockDone.countDown();
                        }
                    }
                    return unit(db);
                });

        Object continuation = Proxy.newProxyInstance(
                classLoaderOf(db),
                new Class<?>[] {cont},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getContext":
                            return emptyContext(db);
                        case "resumeWith": {
                            Object v = args != null && args.length > 0 ? args[0] : null;
                            Throwable f = failureOf(v);
                            if (f != null) failure.compareAndSet(null, f);
                            finished.countDown();
                            return null;
                        }
                        default:
                            if (isObjectMethod(method, proxy, args)) return objectMethod(method, proxy, args);
                            return null;
                    }
                });

        Object invoked = use.invoke(db, Boolean.FALSE, block, continuation);
        Object suspended = coroutineSuspended(db);
        boolean didSuspend = suspended != null && invoked == suspended;
        if (didSuspend && !finished.await(POOL_WAIT_MS, TimeUnit.MILLISECONDS)) {
            throw new TaskFailure(new CancellationException("宿主连接挂起超时；中止任务，禁止换通路重跑"));
        }
        if (!blockDone.await(BLOCK_GRACE_MS, TimeUnit.MILLISECONDS)) {
            return Outcome.fail("写入块未在宽限内执行（useConnection 未回调）");
        }
        Throwable f = failure.get();
        if (f != null) {
            if (f instanceof TaskFailure tf) throw tf;
            return Outcome.fail("池通路写入失败：" + brief(f), f);
        }
        if (!ran.get()) return Outcome.fail("池通路未回调到写入块");
        return Outcome.ok(result.get());
    }

    // ------------------------------------------------------------------ 通路 2：自带连接

    private static <T> Outcome<T> ownRoute(Object db, HostTask<T> task, boolean transactional) throws Exception {
        Object conn = null;
        try {
            Object manager = fieldValue(db, "connectionManager");
            Object cfg = manager == null ? null : fieldValue(manager, "configuration");
            if (cfg == null) return Outcome.fail("取不到 RoomDatabase.connectionManager.configuration");
            Object driver = callNoArg(cfg, "getSqliteDriver");
            if (driver == null) return Outcome.fail("configuration.getSqliteDriver() 取不到驱动");
            Path path = dbPath();
            if (!Files.isRegularFile(path)) return Outcome.fail("拿不到曲库文件路径：" + path);
            conn = driver.getClass().getMethod("open", String.class).invoke(driver, path.toString());
            if (conn == null) return Outcome.fail("SQLiteDriver.open 返回 null");
            Object tracker = callNoArg(db, "getInvalidationTracker");
            if (tracker == null) return Outcome.fail("取不到 InvalidationTracker");
            if (!configureConnection(tracker, conn)) {
                return Outcome.fail("失效追踪器上没有可用的 configureConnection(SQLiteConnection)");
            }
            HostSql sql = new HostSql(conn);
            sql.exec("PRAGMA busy_timeout=5000");
            sql.exec("PRAGMA foreign_keys=ON");
            String fk = sql.queryStrings("PRAGMA foreign_keys").stream().findFirst().orElse("");
            if (!"1".equals(fk.trim())) {
                return Outcome.fail("自带连接 PRAGMA foreign_keys=ON 未生效（读到 " + fk + "）");
            }
            T value = runTask(sql, conn, task, transactional);
            refreshInvalidation(db);
            return Outcome.ok(value);
        } finally {
            closeQuietly(conn);
        }
    }

    /** 按「名字候选 + 参数类型 isInstance(conn)」找追踪器的逐连接装配钩子。 */
    private static boolean configureConnection(Object tracker, Object conn) {
        for (String name : new String[] {"configureConnection", "internalInit$room_runtime", "internalInit"}) {
            for (Method m : tracker.getClass().getMethods()) {
                if (!name.equals(m.getName()) || m.getParameterCount() != 1) continue;
                if (!m.getParameterTypes()[0].isInstance(conn)) continue;
                try {
                    m.invoke(tracker, conn);
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "装配失效追踪失败（" + m.getName() + "）：" + brief(t));
                    return false;
                }
            }
        }
        return false;
    }

    private static <T> T runTask(HostSql sql, Object conn, HostTask<T> task, boolean transactional) throws Exception {
        if (!transactional) return task.run(sql);
        boolean own = !inTransaction(conn);
        boolean begun = false;
        String savepoint = null;
        if (own) {
            sql.exec("BEGIN");
            begun = true;
        } else {
            savepoint = "nd_task_" + Long.toUnsignedString(System.nanoTime());
            sql.exec("SAVEPOINT " + savepoint);
        }
        try {
            T value = task.run(sql);
            if (begun) {
                sql.exec("COMMIT");
            } else if (savepoint != null) {
                sql.exec("RELEASE SAVEPOINT " + savepoint);
            }
            return value;
        } catch (Throwable t) {
            if (begun) {
                try {
                    sql.exec("ROLLBACK");
                } catch (Throwable ignored) {
                    // 回滚失败只能记日志
                }
            } else if (savepoint != null) {
                try {
                    sql.exec("ROLLBACK TO SAVEPOINT " + savepoint);
                    sql.exec("RELEASE SAVEPOINT " + savepoint);
                } catch (Throwable rollbackError) {
                    t.addSuppressed(rollbackError);
                }
            }
            if (t instanceof TaskFailure tf) throw tf;
            throw new TaskFailure(t);
        }
    }

    // ------------------------------------------------------------------ 数据库锚点

    private static Object resolveDatabase() {
        Object cached = database;
        if (cached != null) return cached;
        Class<?> dbCls = load(CLS_DB, null);
        if (dbCls == null) {
            Log.w(TAG, "宿主里找不到 " + CLS_DB);
            return null;
        }
        for (String holder : DB_HOLDER_CANDIDATES) {
            Object v = fromHolder(holder, dbCls);
            if (v != null) {
                database = v;
                Log.i(TAG, "宿主 AppDatabase 命中锚点 " + holder);
                return v;
            }
        }
        // 已知锚点全失效：扫 AppDatabase 的嵌套类与 data 包（只读形状，不做别的）
        for (Class<?> nested : dbCls.getDeclaredClasses()) {
            Object v = fromHolder(nested.getName(), dbCls);
            if (v != null) {
                database = v;
                Log.i(TAG, "宿主 AppDatabase 命中嵌套类 " + nested.getName());
                return v;
            }
        }
        Object scanned = scanDataPackage(dbCls);
        if (scanned != null) {
            database = scanned;
            Log.i(TAG, "宿主 AppDatabase 由 data 包扫描命中");
        }
        return database;
    }

    private static Object scanDataPackage(Class<?> dbCls) {
        try {
            var source = dbCls.getProtectionDomain().getCodeSource();
            if (source == null) return null;
            Path jar = Path.of(source.getLocation().toURI());
            try (ZipFile zf = new ZipFile(jar.toFile())) {
                var entries = zf.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (!name.startsWith("com/xuncorp/voxzen/data/") || !name.endsWith(".class")) continue;
                    String cn = name.substring(0, name.length() - 6).replace('/', '.');
                    Object v = fromHolder(cn, dbCls);
                    if (v != null) return v;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "扫描 data 包失败：" + brief(t));
        }
        return null;
    }

    /** 从持有者类里按形状取 AppDatabase（不认混淆成员名）。 */
    private static Object fromHolder(String holder, Class<?> dbCls) {
        Class<?> h = load(holder, null);
        if (h == null) return null;
        for (Method m : h.getMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) continue;
            if (!dbCls.isAssignableFrom(m.getReturnType())) continue;
            Object v = invokeQuietly(m, null);
            if (v != null) return v;
        }
        for (Field f : h.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (!dbCls.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object v = f.get(null);
                if (v != null) return v;
            } catch (Throwable ignored) {
                // 单个字段读不到继续找
            }
        }
        return null;
    }

    private static Method findUseConnection(Class<?> cls, Class<?> f2, Class<?> cont) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getMethods()) {
                if (!"useConnection".equals(m.getName()) || m.getParameterCount() != 3) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps[0] != boolean.class && ps[0] != Boolean.class) continue;
                if (!ps[1].isAssignableFrom(f2) || !ps[2].isAssignableFrom(cont)) continue;
                return m;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 连接与语句

    /** 从 Transactor 取原生连接：按名字与形状认，不比 Class 相等（跨类加载器会假失败）。 */
    private static Object rawConnection(Object transactor) {
        if (transactor == null) return null;
        Method[] methods = transactor.getClass().getMethods();
        for (Method m : methods) {
            if (m.getParameterCount() == 0 && m.getName().startsWith("getRawConnection")) {
                Object c = invokeFlexible(m, transactor);
                if (canPrepare(c)) return c;
            }
        }
        for (Method m : methods) {
            if (m.getParameterCount() == 0 && m.getName().startsWith("getDelegate")) {
                Object c = invokeFlexible(m, transactor);
                if (canPrepare(c)) return c;
            }
        }
        for (Method m : methods) {
            if (m.getParameterCount() != 0 || "getClass".equals(m.getName())) continue;
            String rt = m.getReturnType().getName();
            if (!rt.startsWith("androidx.sqlite.") && !rt.startsWith("androidx.room.coroutines.")) continue;
            Object c = invokeQuietly(m, transactor);
            if (canPrepare(c)) return c;
        }
        return null;
    }

    private static boolean canPrepare(Object o) {
        return o != null && prepareMethod(o) != null;
    }

    private static Method prepareMethod(Object o) {
        Method m = methodOf(o, "prepare", String.class);
        if (m == null) return null;
        return m.getReturnType().getName().startsWith("androidx.sqlite.") ? m : null;
    }

    /**
     * 取对象上的方法：优先从它实现的 {@code androidx.sqlite.*} 接口上取。
     *
     * <p>为什么：池连接的真实类型是 {@code androidx.room.coroutines.ConnectionWithLock}（包内可见），
     * 直接拿实现类上的 public 方法在插件里调用会抛 {@code IllegalAccessException}；接口是 public 的，
     * 从接口取方法再 {@code setAccessible} 就没问题。
     */
    static Method methodOf(Object target, String name, Class<?>... params) {
        if (target == null) return null;
        for (Class<?> itf : allInterfaces(target.getClass())) {
            if (!itf.getName().startsWith("androidx.sqlite.")) continue;
            try {
                Method m = itf.getMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 换下一个接口
            } catch (Throwable t) {
                return null;
            }
        }
        try {
            Method m = target.getClass().getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 同 {@link #methodOf}，但按类型取（用于语句类，构造时还没有实例）。 */
    static Method ifaceMethod(Class<?> cls, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> itf : allInterfaces(cls)) {
            if (!itf.getName().startsWith("androidx.sqlite.")) continue;
            try {
                Method m = itf.getMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 换下一个接口
            }
        }
        Method m = cls.getMethod(name, params);
        m.setAccessible(true);
        return m;
    }

    private static List<Class<?>> allInterfaces(Class<?> cls) {
        List<Class<?>> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            collectInterfaces(c, out);
        }
        return out;
    }

    private static void collectInterfaces(Class<?> cls, List<Class<?>> out) {
        for (Class<?> itf : cls.getInterfaces()) {
            if (!out.contains(itf)) {
                out.add(itf);
                collectInterfaces(itf, out);
            }
        }
    }

    private static boolean inTransaction(Object conn) {
        try {
            Method m = methodOf(conn, "inTransaction");
            return m != null && (Boolean) m.invoke(conn);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void refreshInvalidation(Object db) {
        try {
            Object tracker = callNoArg(db, "getInvalidationTracker");
            if (tracker == null) return;
            tracker.getClass().getMethod("refreshAsync").invoke(tracker);
        } catch (Throwable t) {
            Log.w(TAG, "失效刷新调用失败（忽略）：" + brief(t));
        }
    }

    /** {@link Sql} 的宿主实现：{@code androidx.sqlite.SQLiteConnection} + prepare/bind/step。 */
    private static final class HostSql implements Sql {

        private final Object conn;
        private final Method prepare;
        private final Method step;
        private final Method close;
        private final Method bindNull;
        private final Method bindLong;
        private final Method bindDouble;
        private final Method bindText;
        private final Method bindBlob;
        private final Method getColumnCount;
        private final Method getColumnName;
        private final Method getText;
        private final Method getLong;
        private final Method getDouble;
        private final Method isNull;
        private volatile int columnBase = -1;

        HostSql(Object conn) throws Exception {
            this.conn = conn;
            Method prep = prepareMethod(conn);
            if (prep == null) throw new IllegalStateException("连接上没有 prepare(String)");
            Class<?> stmtCls = prep.getReturnType();
            this.prepare = prep;
            // 语句对象同样可能是包内可见的实现类：优先从 androidx.sqlite.* 接口取方法
            this.step = ifaceMethod(stmtCls, "step");
            this.close = ifaceMethod(stmtCls, "close");
            this.bindNull = ifaceMethod(stmtCls, "bindNull", int.class);
            this.bindLong = ifaceMethod(stmtCls, "bindLong", int.class, long.class);
            this.bindDouble = ifaceMethod(stmtCls, "bindDouble", int.class, double.class);
            this.bindText = ifaceMethod(stmtCls, "bindText", int.class, String.class);
            this.bindBlob = ifaceMethod(stmtCls, "bindBlob", int.class, byte[].class);
            this.getColumnCount = ifaceMethod(stmtCls, "getColumnCount");
            this.getColumnName = ifaceMethod(stmtCls, "getColumnName", int.class);
            this.getText = ifaceMethod(stmtCls, "getText", int.class);
            this.getLong = ifaceMethod(stmtCls, "getLong", int.class);
            this.getDouble = ifaceMethod(stmtCls, "getDouble", int.class);
            this.isNull = ifaceMethod(stmtCls, "isNull", int.class);
        }

        @Override
        public void exec(String sql, Object... args) throws Exception {
            execUpdate(sql, args);
        }

        @Override
        public int execUpdate(String sql, Object... args) throws Exception {
            Object st = prepare.invoke(conn, sql);
            try {
                bindAll(st, args);
                step.invoke(st);
            } finally {
                closeQuietly(st, close);
            }
            return changes();
        }

        @Override
        public void query(String sql, Object[] args, RowReader reader) throws Exception {
            Object st = prepare.invoke(conn, sql);
            try {
                bindAll(st, args);
                StmtView view = new StmtView(st);
                while (Boolean.TRUE.equals(step.invoke(st))) {
                    reader.row(view);
                }
            } finally {
                closeQuietly(st, close);
            }
        }

        @Override
        public long queryLong(String sql, Object... args) throws Exception {
            long[] out = new long[1];
            query(sql, args, stmt -> out[0] = stmt.getLong(0));
            return out[0];
        }

        @Override
        public List<String> queryStrings(String sql, Object... args) throws Exception {
            List<String> out = new ArrayList<>();
            query(sql, args, stmt -> {
                if (stmt.columnCount() > 0 && !stmt.isNull(0)) out.add(stmt.getText(0));
            });
            return out;
        }

        private void bindAll(Object st, Object[] args) throws Exception {
            if (args == null) return;
            for (int i = 0; i < args.length; i++) {
                Object v = args[i];
                int index = i + 1; // 绑定参数是 1 基
                if (v == null) {
                    bindNull.invoke(st, index);
                } else if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
                    bindLong.invoke(st, index, ((Number) v).longValue());
                } else if (v instanceof Boolean b) {
                    bindLong.invoke(st, index, b ? 1L : 0L);
                } else if (v instanceof Number n) {
                    bindDouble.invoke(st, index, n.doubleValue());
                } else if (v instanceof byte[] blob) {
                    bindBlob.invoke(st, index, blob);
                } else {
                    bindText.invoke(st, index, String.valueOf(v));
                }
            }
        }

        /** 同连接读 {@code SELECT changes()}（只反映最近一条已完成语句）。 */
        private int changes() throws Exception {
            Object st = prepare.invoke(conn, "SELECT changes()");
            try {
                if (!Boolean.TRUE.equals(step.invoke(st))) return 0;
                return (int) readLong(st, 0);
            } finally {
                closeQuietly(st, close);
            }
        }

        /** 读取列索引基（androidx.sqlite 一般 0 基；1 基实现会在 0 处抛异常）。 */
        private int base() {
            int b = columnBase;
            if (b >= 0) return b;
            Object st = null;
            try {
                st = prepare.invoke(conn, "SELECT 1");
                Object name = getColumnName.invoke(st, 0);
                b = name != null ? 0 : 1;
            } catch (Throwable t) {
                b = 1;
            } finally {
                closeQuietly(st, close);
            }
            columnBase = b;
            return b;
        }

        private long readLong(Object st, int column) throws Exception {
            int index = base() + column;
            try {
                return (Long) getLong.invoke(st, index);
            } catch (ClassCastException e) {
                Object v = getLong.invoke(st, index);
                return v instanceof Number n ? n.longValue() : 0L;
            }
        }

        private final class StmtView implements Stmt {
            private final Object st;

            StmtView(Object st) {
                this.st = st;
            }

            @Override
            public int columnCount() {
                try {
                    return (Integer) getColumnCount.invoke(st);
                } catch (Throwable t) {
                    return 0;
                }
            }

            @Override
            public boolean isNull(int column) {
                try {
                    return (Boolean) isNull.invoke(st, base() + column);
                } catch (Throwable t) {
                    return true;
                }
            }

            @Override
            public long getLong(int column) {
                try {
                    return readLong(st, column);
                } catch (Throwable t) {
                    return 0L;
                }
            }

            @Override
            public double getDouble(int column) {
                try {
                    Object v = getDouble.invoke(st, base() + column);
                    return v instanceof Number n ? n.doubleValue() : 0d;
                } catch (Throwable t) {
                    return 0d;
                }
            }

            @Override
            public String getText(int column) {
                try {
                    Object v = getText.invoke(st, base() + column);
                    return v == null ? null : String.valueOf(v);
                } catch (Throwable t) {
                    return null;
                }
            }
        }
    }

    // ------------------------------------------------------------------ 反射小工具

    private record Outcome<T>(boolean ok, T value, String why, Throwable cause) {
        static <T> Outcome<T> ok(T value) {
            return new Outcome<>(true, value, "", null);
        }

        static <T> Outcome<T> fail(String why) {
            return new Outcome<>(false, null, why, null);
        }

        static <T> Outcome<T> fail(String why, Throwable cause) {
            return new Outcome<>(false, null, why, cause);
        }
    }

    static Class<?> load(String name, Object ctx) {
        try {
            ClassLoader loader = ctx != null ? classLoaderOf(ctx) : HostDb.class.getClassLoader();
            return Class.forName(name, false, loader);
        } catch (Throwable t) {
            return null;
        }
    }

    static ClassLoader classLoaderOf(Object o) {
        ClassLoader loader = o.getClass().getClassLoader();
        return loader != null ? loader : HostDb.class.getClassLoader();
    }

    static Object staticInstance(String className) {
        Class<?> cls = load(className, null);
        if (cls == null) return null;
        try {
            return cls.getField("INSTANCE").get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    static Object fieldValue(Object target, String name) {
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                // 继续往父类找
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    static Object callNoArg(Object target, String name) {
        if (target == null) return null;
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getMethods()) {
                if (!name.equals(m.getName()) || m.getParameterCount() != 0) continue;
                return invokeQuietly(m, target);
            }
        }
        return null;
    }

    static Object invokeQuietly(Method m, Object target) {
        try {
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object invokeFlexible(Method m, Object target) {
        try {
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object unit(Object ctx) {
        Class<?> cls = load(CLS_UNIT, ctx);
        try {
            return cls == null ? null : cls.getField("INSTANCE").get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object emptyContext(Object ctx) {
        Class<?> cls = load(CLS_EMPTY_CONTEXT, ctx);
        try {
            return cls == null ? null : cls.getField("INSTANCE").get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object coroutineSuspended(Object ctx) {
        Class<?> cls = load(CLS_INTRINSICS, ctx);
        try {
            return cls == null ? null : cls.getField("COROUTINE_SUSPENDED").get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Throwable failureOf(Object value) {
        if (value == null) return null;
        Class<?> cls = load(CLS_RESULT_FAILURE, value);
        if (cls == null || !cls.isInstance(value)) return null;
        try {
            Field f = cls.getDeclaredField("exception");
            f.setAccessible(true);
            Object t = f.get(value);
            return t instanceof Throwable th ? th : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isObjectMethod(Method m, Object proxy, Object[] args) {
        return m.getDeclaringClass() == Object.class;
    }

    private static Object objectMethod(Method m, Object proxy, Object[] args) {
        return switch (m.getName()) {
            case "equals" -> proxy == (args == null ? null : args[0]);
            case "hashCode" -> System.identityHashCode(proxy);
            case "toString" -> "spw-navidrome-proxy";
            default -> null;
        };
    }

    static void closeQuietly(Object o) {
        if (o == null) return;
        try {
            Method m = methodOf(o, "close");
            if (m != null) m.invoke(o);
        } catch (Throwable ignored) {
            // 关不掉就算了
        }
    }

    private static void closeQuietly(Object stmt, Method close) {
        if (stmt == null) return;
        try {
            close.invoke(stmt);
        } catch (Throwable ignored) {
            // 关不掉就算了
        }
    }

    public static String brief(Throwable t) {
        if (t == null) return "null";
        String msg = t.getMessage();
        String head = t.getClass().getName() + (msg == null ? "" : ": " + msg);
        return head.length() > 400 ? head.substring(0, 400) + "…" : head;
    }
}
