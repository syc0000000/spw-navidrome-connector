package com.nbbnbb.spw.navidrome.core;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * 唯一允许触碰宿主类 / 宿主 API 的线程。
 *
 * <p>为什么必须单线程：宿主启动时会在自己的 Kotlin object 静态初始化里回调插件；如果插件同时在别的线程
 * 反射读宿主类，两边会交叉等待，表现为「插件跟着播放器一起启动时卡死」。所有宿主交互（取数据库实例、
 * 写库、装配拦截器、读当前曲目）都投递到这里串行执行。
 */
public final class HostWorker {

    private static final HostWorker INSTANCE = new HostWorker();
    private static final int CAPACITY = 256;

    private final LinkedBlockingDeque<Runnable> queue = new LinkedBlockingDeque<>(CAPACITY);
    private volatile Thread thread;
    private volatile boolean running;

    private HostWorker() {}

    public static HostWorker get() {
        return INSTANCE;
    }

    /** 启动线程（不触碰任何宿主类）。 */
    public synchronized void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::loop, "spw-nd-host");
        t.setDaemon(true);
        t.setContextClassLoader(HostWorker.class.getClassLoader());
        thread = t;
        t.start();
    }

    public synchronized void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        queue.clear();
        if (t != null && t != Thread.currentThread()) t.interrupt();
    }

    public boolean isOnWorkerThread() {
        return thread != null && Thread.currentThread() == thread;
    }

    /** 入队（队尾）。永不阻塞、永不抛异常；队列满则丢弃并记一行日志。 */
    public boolean submit(Runnable task) {
        return offer(task, false);
    }

    /** 插队（队首）：用于「用户马上要看到」的任务，例如换曲时的歌词预取。 */
    public boolean submitFast(Runnable task) {
        return offer(task, true);
    }

    private boolean offer(Runnable task, boolean first) {
        if (task == null || !running) return false;
        boolean accepted = first ? queue.offerFirst(task) : queue.offerLast(task);
        if (!accepted) Log.w("host", "宿主交互队列已满，丢弃一个任务");
        return accepted;
    }

    /** 投递并等待结果（调用方不得是 worker 线程）。超时或线程未启动返回 false。 */
    public boolean submitAndAwait(Runnable task, long timeoutMs) {
        if (task == null) return false;
        if (isOnWorkerThread()) {
            task.run();
            return true;
        }
        CountDownLatch done = new CountDownLatch(1);
        Runnable wrapped = () -> {
            try {
                task.run();
            } finally {
                done.countDown();
            }
        };
        if (!offer(wrapped, false)) return false;
        try {
            return done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void loop() {
        while (running) {
            Runnable task;
            try {
                task = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!running) break;
                continue;
            }
            if (task == null) continue;
            try {
                task.run();
            } catch (Throwable t) {
                // 任务内部异常不得终止线程
                Log.w("host", "宿主交互任务异常（已隔离）：" + t, t);
            }
        }
    }
}
