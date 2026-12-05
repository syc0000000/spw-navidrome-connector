package com.nbbnbb.spw.navidrome;

import com.nbbnbb.spw.navidrome.core.HostWorker;
import com.nbbnbb.spw.navidrome.core.Log;
import com.nbbnbb.spw.navidrome.core.Perf;
import com.nbbnbb.spw.navidrome.host.HostCoverHook;
import com.nbbnbb.spw.navidrome.host.HostPlayback;
import com.nbbnbb.spw.navidrome.host.HostRefreshHook;
import com.nbbnbb.spw.navidrome.net.Subsonic;
import com.nbbnbb.spw.navidrome.svc.Credentials;
import com.nbbnbb.spw.navidrome.svc.Library;
import com.nbbnbb.spw.navidrome.svc.Sync;
import com.nbbnbb.spw.navidrome.ui.ConfigPage;
import com.xuncorp.spw.workshop.api.PluginContext;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.SpwPlugin;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.config.ConfigHelper;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 插件主类：生命周期 + 配置页按钮入口。
 *
 * <p>启动顺序（宿主 UI 线程上必须很快返回）：日志 → 数据目录 → 起唯一宿主交互线程 → 起定时器 →
 * 异步恢复已保存的连接。任何一步失败都只降级，不让宿主卡住或崩溃。
 */
public final class NavidromePlugin extends SpwPlugin {

    public static final String ID = "com.nbbnbb.spw.navidrome";
    private static final String TAG = "plugin";

    private static volatile Path dataDir;
    private static volatile ScheduledExecutorService scheduler;
    private static volatile boolean started;

    public NavidromePlugin(PluginContext pluginContext) {
        super(pluginContext);
    }

    @Override
    public synchronized void start() {
        if (started) return;
        try {
            Path dir = dataDir();
            Log.init(dir);
            Log.i(TAG, "启动：SPW " + getPluginContext().getSpwVersion() + "，插件 "
                    + getPluginContext().getPluginVersion() + "，数据目录 " + dir);
            boolean transform = WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM);
            boolean read = WorkshopApi.manager().isPermissionGranted(PluginPermission.LIBRARY_READ);
            Log.i(TAG, "权限：class-transform=" + transform + "，library-read=" + read
                    + (read ? "" : "（未授予时用「流服务最近请求」判断当前曲目）"));

            HostWorker.get().start();
            Sync.init(dir);
            // 四个官方 Hook 都必须在 start() 线程注册（宿主约定）
            Log.i(TAG, HostCoverHook.install(Sync::coverBytesForSong));
            Log.i(TAG, HostPlayback.install());
            Log.i(TAG, HostRefreshHook.install(Sync::repairReadable));
            Log.i(TAG, ConfigPage.install());

            ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "spw-nd-timer");
                t.setDaemon(true);
                return t;
            });
            timers.scheduleAtFixedRate(() -> HostWorker.get().submit(Sync::tick), 1, 1, TimeUnit.SECONDS);
            // 关键路径耗时采样只写内存，由这条定时任务落盘（宿主回调线程上不许写盘）
            timers.scheduleAtFixedRate(Perf::dump, 3, 3, TimeUnit.SECONDS);
            // 宿主「刷新音乐库」走的是 suspend 入口，Hook 挂不上；这里 10 秒查一次（一次便宜的计数）
            timers.scheduleAtFixedRate(() -> HostWorker.get().submit(Sync::repairReadable), 5, 10, TimeUnit.SECONDS);
            timers.scheduleAtFixedRate(() -> HostWorker.get().submit(Sync::keepAlive), 15, 30, TimeUnit.SECONDS);
            scheduler = timers;

            HostWorker.get().submit(NavidromePlugin::restoreSession);
            // Hook 只覆盖之后新建的播放器：启动时已经存在的那个补一次
            HostWorker.get().submit(() -> Log.i(TAG, "启动补齐当前播放器：" + HostPlayback.arm()));
            started = true;
        } catch (Throwable t) {
            Log.e(TAG, "启动失败（已降级，宿主不受影响）", t);
        }
    }

    @Override
    public synchronized void stop() {
        if (!started) return;
        started = false;
        ScheduledExecutorService timers = scheduler;
        scheduler = null;
        if (timers != null) timers.shutdownNow();
        try {
            Sync.stop();
        } catch (Throwable t) {
            Log.w(TAG, "停止同步层失败：" + message(t));
        }
        HostCoverHook.uninstall();
        HostRefreshHook.uninstall();
        HostPlayback.uninstall();
        ConfigPage.uninstall();
        HostWorker.get().stop();
        Log.i(TAG, "已停止");
    }

    @Override
    public void delete() {
        stop();
    }

    // ------------------------------------------------------------------ 配置页按钮

    /** 配置页「确定」的回调（在后台线程上调用）。 */
    public interface LoginListener {
        void onResult(boolean ok, String message);
    }

    /**
     * 校验连接 → 加密保存凭据 → 连接并同步曲库。
     *
     * <p>密码留空、且地址与用户名和已保存凭据一致时，沿用已保存的密码（表单页不要求重输密码）。
     * 结果通过 {@code listener} 回传；网络与写库都在后台线程，调用方可以直接更新界面状态。
     */
    public static void login(String address, String username, String password, boolean allowHttp, LoginListener listener) {
        LoginListener done = listener == null ? (ok, msg) -> {} : listener;
        final String addr = address == null ? "" : address.trim();
        final String user = username == null ? "" : username.trim();
        char[] pw = password == null ? new char[0] : password.toCharArray();
        if (addr.isEmpty() || user.isEmpty()) {
            done.onResult(false, "请先填写服务器地址和用户名");
            return;
        }
        if (pw.length == 0) {
            char[] saved = savedPassword(addr, user);
            if (saved == null) {
                done.onResult(false, "请填写密码");
                return;
            }
            pw = saved;
        }
        final char[] secret = pw;
        Thread worker = new Thread(() -> {
            try (Subsonic probe = new Subsonic(addr, user, secret, allowHttp)) {
                probe.ping();
                new Credentials(dataDir()).save(addr, user, secret, allowHttp);
                Sync.connect(addr, user, secret, allowHttp);
                done.onResult(true, "登录成功，正在同步曲库");
            } catch (Throwable e) {
                done.onResult(false, "登录失败：" + message(e));
            }
        }, "spw-nd-login");
        worker.setDaemon(true);
        worker.start();
    }

    /** 宿主自带配置页的「连接并保存」按钮（表单页可用时用户不会点到这里）。 */
    public static void connectAndSave() {
        try {
            ConfigHelper config = WorkshopApi.manager().createConfigManager().getConfig("navidrome.json");
            String address = config.get("server.address", "");
            String username = config.get("server.username", "");
            String password = config.get("server.password", "");
            boolean allowHttp = config.get("server.allowHttp", true);
            login(address, username, password, allowHttp, (ok, msg) -> {
                if (ok) clearPlaintextPassword();
                toast(msg, ok ? WorkshopApi.Ui.ToastType.Success : WorkshopApi.Ui.ToastType.Error);
            });
        } catch (Throwable t) {
            toast("读取配置失败：" + message(t), WorkshopApi.Ui.ToastType.Error);
        }
    }

    public static void syncNow() {
        if (!Sync.connected()) {
            toast("尚未连接：请先「连接并保存」", WorkshopApi.Ui.ToastType.Warning);
            return;
        }
        Sync.syncNow();
        toast("已开始同步", WorkshopApi.Ui.ToastType.Success);
    }

    public static void disconnect() {
        try {
            Sync.disconnect();
            new Credentials(dataDir()).clear();
            toast("已断开并清除本机凭据（已写入曲库的行保留，可在「维护」里撤销）", WorkshopApi.Ui.ToastType.Success);
        } catch (Throwable t) {
            toast("清除凭据失败：" + message(t), WorkshopApi.Ui.ToastType.Error);
        }
    }

    public static void showStatus() {
        toast(Sync.status().summary(), WorkshopApi.Ui.ToastType.Success);
    }

    public static void purgeLibrary() {
        Thread worker = new Thread(() -> {
            try {
                Library.WriteResult result = Library.purge();
                toast(result.ok() ? "已撤销：" + result.summary() : "撤销" + result.summary(),
                        result.ok() ? WorkshopApi.Ui.ToastType.Success : WorkshopApi.Ui.ToastType.Error);
            } catch (Throwable t) {
                toast("撤销失败：" + message(t), WorkshopApi.Ui.ToastType.Error);
            }
        }, "spw-nd-purge");
        worker.setDaemon(true);
        worker.start();
    }

    public static void showLogPath() {
        Path file = Log.file();
        toast(file == null ? "日志尚未初始化" : "日志：" + file, WorkshopApi.Ui.ToastType.Success);
    }

    // ------------------------------------------------------------------ 配置页预填

    /** 表单页预填：服务器地址（已保存凭据优先，其次配置项）。 */
    public static String savedAddress() {
        Credentials.Login saved = savedLogin();
        return saved != null ? saved.address() : configValue("server.address", "");
    }

    /** 表单页预填：用户名（已保存凭据优先，其次配置项）。 */
    public static String savedUsername() {
        Credentials.Login saved = savedLogin();
        return saved != null ? saved.username() : configValue("server.username", "");
    }

    /** 表单页预填：是否允许明文 HTTP。 */
    public static boolean savedAllowHttp() {
        Credentials.Login saved = savedLogin();
        return saved != null ? saved.allowHttp() : configValue("server.allowHttp", true);
    }

    /** 本机是否已保存凭据（决定密码框提示「留空则沿用已保存的密码」）。 */
    public static boolean hasSavedLogin() {
        return savedLogin() != null;
    }

    private static Credentials.Login savedLogin() {
        try {
            return new Credentials(dataDir()).load().orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static char[] savedPassword(String address, String username) {
        Credentials.Login saved = savedLogin();
        if (saved == null) return null;
        if (!saved.address().equals(address) || !saved.username().equals(username)) return null;
        return saved.password();
    }

    private static <T> T configValue(String key, T fallback) {
        try {
            return WorkshopApi.manager().createConfigManager().getConfig("navidrome.json").get(key, fallback);
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------ 内部

    private static void restoreSession() {
        try {
            Optional<Credentials.Login> login = new Credentials(dataDir()).load();
            if (login.isEmpty()) {
                Log.i(TAG, "没有已保存的凭据，等待在配置页连接");
                return;
            }
            Credentials.Login saved = login.get();
            Log.i(TAG, "恢复已保存的连接：" + saved.address() + "（用户 " + saved.username() + "）");
            Sync.connect(saved.address(), saved.username(), saved.password(), saved.allowHttp());
        } catch (Throwable t) {
            Log.w(TAG, "恢复连接失败：" + message(t));
        }
    }

    private static void clearPlaintextPassword() {
        try {
            ConfigHelper config = WorkshopApi.manager().createConfigManager().getConfig("navidrome.json");
            config.set("server.password", "");
            config.save();
        } catch (Throwable t) {
            Log.w(TAG, "清空配置里的明文密码失败：" + message(t));
        }
    }

    private static Path dataDir() {
        Path dir = dataDir;
        if (dir != null) return dir;
        Path resolved;
        try {
            ConfigHelper config = WorkshopApi.manager().createConfigManager().getConfig();
            Path path = config.getConfigPath();
            Path parent = path == null ? null : path.getParent();
            resolved = parent != null ? parent : Path.of(System.getProperty("user.home", "."), ".spw-navidrome");
        } catch (Throwable t) {
            resolved = Path.of(System.getProperty("user.home", "."), ".spw-navidrome");
        }
        dataDir = resolved;
        return resolved;
    }

    private static void toast(String text, WorkshopApi.Ui.ToastType type) {
        try {
            WorkshopApi.ui().toast(text, type);
        } catch (Throwable t) {
            Log.w(TAG, "提示失败：" + message(t));
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String message(Throwable t) {
        if (t == null) return "未知错误";
        String msg = t.getMessage();
        String head = t.getClass().getSimpleName() + (msg == null ? "" : ": " + msg);
        return head.length() > 200 ? head.substring(0, 200) + "…" : head;
    }
}
