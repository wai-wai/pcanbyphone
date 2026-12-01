package com.smalleryuan.pcan.curve;

/**
 * 单信号环形采样缓冲（时间戳 + 物理值）。RX 线程单写，UI 线程读快照，
 * 方法级 synchronized 保证一致性（订阅信号量小、写入频率低，锁开销可忽略）。
 * 容量固定，满后环形覆盖最旧点。
 */
public final class SeriesBuffer {

    /** 缓冲快照：当前全部有效点（按时间升序） */
    public static final class Snapshot {
        public final long[] times;   // ms
        public final float[] values;
        /** 最新点时间（缓冲为空时为 0） */
        public final long newestMs;

        Snapshot(long[] times, float[] values, long newestMs) {
            this.times = times;
            this.values = values;
            this.newestMs = newestMs;
        }
    }

    private final long[] times;
    private final float[] values;
    private int head;   // 下一个写入位置
    private int count;  // 有效点数（<= capacity）

    public SeriesBuffer(int capacity) {
        if (capacity <= 0) capacity = 1;
        times = new long[capacity];
        values = new float[capacity];
    }

    /** 追加一点（时间应单调不减；相同时仍写入） */
    public synchronized void add(long tMs, float v) {
        times[head] = tMs;
        values[head] = v;
        head = (head + 1) % times.length;
        if (count < times.length) count++;
    }

    /** 快照：复制当前全部有效点，时间升序 */
    public synchronized Snapshot snapshot() {
        long[] t = new long[count];
        float[] v = new float[count];
        int start = (head - count + times.length) % times.length;
        for (int i = 0; i < count; i++) {
            int idx = (start + i) % times.length;
            t[i] = times[idx];
            v[i] = values[idx];
        }
        long newest = count > 0 ? times[(head - 1 + times.length) % times.length] : 0;
        return new Snapshot(t, v, newest);
    }

    public synchronized int size() {
        return count;
    }

    public synchronized void clear() {
        head = 0;
        count = 0;
    }
}
