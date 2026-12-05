package com.nbbnbb.spw.navidrome.host;

import com.nbbnbb.spw.navidrome.core.Log;
import com.xuncorp.spw.workshop.api.PluginPermission;
import com.xuncorp.spw.workshop.api.WorkshopApi;
import com.xuncorp.spw.workshop.api.hook.HookHandle;
import com.xuncorp.spw.workshop.api.hook.MethodHook;
import com.xuncorp.spw.workshop.api.hook.MethodHookParam;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 宿主「刷新音乐库」之后，把被标成不可读的远程行恢复回来。
 *
 * <p>宿主重读标签时会逐行 {@code UPDATE Track SET readable=? WHERE id=?}，读不到标签的 {@code http://} 行
 * 就被标成不可读。逐行 Hook 那条 SQL 风险高（会插在宿主的批次中间），所以这里只挂
 * {@code RepoService} 上<b>公开的刷新入口</b>，在它们返回后<b>定时补修</b>：
 * 扫描是异步的（内部 launch 协程），所以在 2s / 8s / 25s 各补一次。
 *
 * <p>入口只有一个：整体重建 {@code rebuildMusicLibrary()}。
 * 「刷新音乐库」按钮走的是 suspend 的 {@code rereadTracks}，宿主 Hook API 不支持挂 suspend 方法，
 * 所以那条路径由调用方的 10 秒轮询兜底（补修幂等、只是一次便宜的计数查询）。
 *
 * <p>补修动作由调用方传入（{@code Sync::repairReadable}），它内部会投递到唯一宿主交互线程。
 * Hook 注册失败时调用方保留 30 秒轮询兜底（{@link #installed()} 为 false）。
 */
public final class HostRefreshHook {

    private static final String TAG = "refresh-hook";
    private static final String CLS_REPO = "com.xuncorp.voxzen.service.RepoService";
    private static final long[] DELAYS_MS = {2_000L, 8_000L, 25_000L};
    private static final int MAX_INFLIGHT = 9;
    private static final long DEBOUNCE_MS = 3_000L;

    /**
     * {方法名, 参数类型（逗号分隔，空串表示无参）}。
     *
     * <p>宿主 Hook API 拒绝 suspend 方法（「Hook method has no supported ordinary body」），
     * 而「刷新音乐库」按钮真正走的 {@code rereadTracks} / {@code addOrUpdateTracks} 都是 suspend，挂不上；
     * 它们下游唯一能挂的普通方法 {@code access$setSnapshotTracks$p} 实测在刷新时并不触发，所以不挂。
     * 这里只挂整体重建入口 {@code rebuildMusicLibrary()}；按钮路径由 10 秒轮询兜底。
     */
    private static final String[][] TARGETS = {
        {"rebuildMusicLibrary", ""},
    };

    private static final List<HookHandle> handles = new ArrayList<>();
    private static volatile Runnable repair;
    private static volatile ScheduledExecutorService timer;
    private static final AtomicInteger inflight = new AtomicInteger();
    private static final AtomicLong lastScheduledAt = new AtomicLong();

    private HostRefreshHook() {}

    /** 在插件 start() 线程调用：注册 Hook（幂等）。返回一行中文摘要。 */
    public static synchronized String install(Runnable repairTask) {
        repair = repairTask;
        if (!handles.isEmpty()) return "刷新自愈 Hook 已注册";
        if (!WorkshopApi.manager().isPermissionGranted(PluginPermission.CLASS_TRANSFORM)) {
            return "未授予「允许修改应用行为与界面」，刷新自愈退回轮询";
        }
        List<String> ok = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String[] target : TARGETS) {
            String name = target[0];
            List<String> params = target[1].isEmpty() ? List.of() : Arrays.asList(target[1].split(","));
            try {
                HookHandle h = WorkshopApi.hookRegistrar()
                        .hookMethod(
                                CLS_REPO,
                                name,
                                params,
                                new MethodHook(100) {
                                    @Override
                                    public void after(MethodHookParam param) {
                                        try {
                                            schedule(name);
                                        } catch (Throwable t) {
                                            Log.d(TAG, "安排补修失败（忽略）：" + t);
                                        }
                                    }
                                });
                handles.add(h);
                ok.add(name);
            } catch (Throwable t) {
                failed.add(name + "（" + HostDb.brief(t) + "）");
            }
        }
        if (handles.isEmpty()) {
            String why = "刷新自愈 Hook 注册失败：" + String.join("；", failed);
            Log.w(TAG, why);
            return why;
        }
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "spw-nd-refresh");
            thread.setDaemon(true);
            return thread;
        });
        String summary = "已注册刷新自愈 Hook：" + String.join("、", ok)
                + (failed.isEmpty() ? "" : "；未挂上：" + String.join("、", failed));
        Log.i(TAG, summary);
        return summary;
    }

    /** 是否有任何入口挂上了（否则调用方保留轮询兜底）。 */
    public static boolean installed() {
        return !handles.isEmpty();
    }

    public static synchronized void uninstall() {
        for (HookHandle h : handles) {
            try {
                h.unhook();
            } catch (Throwable e) {
                Log.w(TAG, "移除刷新自愈 Hook 失败：" + HostDb.brief(e));
            }
        }
        handles.clear();
        repair = null;
        ScheduledExecutorService t = timer;
        timer = null;
        if (t != null) t.shutdownNow();
    }

    private static void schedule(String source) {
        ScheduledExecutorService t = timer;
        Runnable task = repair;
        if (t == null || task == null) return;
        long now = System.currentTimeMillis();
        long last = lastScheduledAt.get();
        if (now - last < DEBOUNCE_MS) return;
        if (!lastScheduledAt.compareAndSet(last, now)) return;
        for (long delay : DELAYS_MS) {
            if (inflight.get() >= MAX_INFLIGHT) return;
            inflight.incrementAndGet();
            t.schedule(
                    () -> {
                        try {
                            task.run();
                        } catch (Throwable ignored) {
                            // 补修本身已吞异常，这里只保证计数归零
                        } finally {
                            inflight.decrementAndGet();
                        }
                    },
                    delay,
                    TimeUnit.MILLISECONDS);
        }
        Log.i(TAG, "宿主刷新了音乐库（" + source + "），已安排 " + DELAYS_MS.length + " 次补修");
    }
}
