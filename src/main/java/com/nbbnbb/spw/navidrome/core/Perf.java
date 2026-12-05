package com.nbbnbb.spw.navidrome.core;

import java.util.concurrent.ArrayBlockingQueue;

/**
 * 关键路径耗时采样：只做内存入队，<b>绝不写盘、不取锁</b>，所以可以在宿主回调线程上调用。
 *
 * <p>宿主回调线程（Coil 取封面线程、播放扩展点歌词钩子）上不能调用 {@link Log}——写盘会拖住关键路径。
 * 所以这些位置只把「标签 + 耗时 + 一句说明」塞进有界队列，由插件自己的定时线程 {@link #dump()} 落盘。
 *
 * <p>{@link #slowMicros} 是记录阈值（微秒）：0 表示全记（排查期用），调大后只留慢样本，日志不会刷屏。
 */
public final class Perf {

    private static final int CAPACITY = 512;
    private static final ArrayBlockingQueue<String> QUEUE = new ArrayBlockingQueue<>(CAPACITY);

    /** 慢于这个耗时的样本才入队（微秒）；0 = 全部记录。 */
    public static volatile long slowMicros = 0L;

    private Perf() {}

    /** 记一条样本：tag 是链路名，detail 是补充说明（可为空），nanos 是耗时。队列满就丢弃，绝不阻塞。 */
    public static void record(String tag, String detail, long nanos) {
        long micros = nanos / 1000L;
        if (micros < slowMicros) return;
        String line = tag + " " + micros + "µs" + (detail == null || detail.isEmpty() ? "" : " " + detail);
        QUEUE.offer(line);
    }

    /** 在插件自己的线程上调用：把积压样本写进日志，返回条数。 */
    public static int dump() {
        int n = 0;
        String line;
        while ((line = QUEUE.poll()) != null) {
            Log.i("perf", line);
            n++;
        }
        return n;
    }

    public static void clear() {
        QUEUE.clear();
    }
}
