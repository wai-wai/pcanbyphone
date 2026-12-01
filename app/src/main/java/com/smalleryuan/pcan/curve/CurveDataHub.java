package com.smalleryuan.pcan.curve;

import com.smalleryuan.pcan.dbc.DbcParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 信号曲线数据枢纽（进程级单例）。RX 链路唯一入口：
 * processReceivedFrame 每帧调用 {@link #onFrame}，命中订阅过的 frameId 时
 * 用 DBC 提取物理值写入对应环形缓冲。
 *
 * v1.5.0 曲线历史回看：订阅通道在页面关闭后仍然保留（session 级），
 * 再次进入曲线页可直接回看打开之前的历史曲线；缓冲上限 MAX_CHANNELS 保护内存。
 */
public final class CurveDataHub {

    /** 单信号通道：DBC 信号定义 + 采样缓冲 */
    public static final class Channel {
        public final DbcParser.DbcSignal signal;
        public final SeriesBuffer buffer;

        Channel(DbcParser.DbcSignal signal, SeriesBuffer buffer) {
            this.signal = signal;
            this.buffer = buffer;
        }
    }

    /** 默认每信号缓冲容量（点） */
    public static final int DEFAULT_CAPACITY = 3000;

    /** 全局通道数上限（每通道 3000 点 ≈ 48KB，64 通道 ≈ 3MB） */
    public static final int MAX_CHANNELS = 64;

    private static final CurveDataHub INSTANCE = new CurveDataHub();

    public static CurveDataHub getInstance() {
        return INSTANCE;
    }

    /** 已订阅（含历史订阅）通道表：frameId → 通道列表，页面关闭不清除 */
    private final Map<Integer, List<Channel>> subscriptions = new HashMap<>();
    /** 当前曲线页活跃订阅的 frameId（仅影响"活跃"标识，不影响记录） */
    private final Map<Integer, Integer> activeCounts = new HashMap<>();
    private int totalChannels = 0;

    // ---------------- 原始帧预记录（曲线历史回看）----------------

    /** 每 ID 原始帧环形缓冲容量 */
    public static final int RAW_CAPACITY = 3000;
    /** 预记录报文数上限（LRU 逐出），64 × 3000 帧 ≈ 3MB */
    public static final int RAW_MAX_IDS = 64;

    /** 单报文原始帧环形缓冲（RX 单线程写 / 订阅时同步回放） */
    static final class RawRing {
        final long[] ts = new long[RAW_CAPACITY];
        final byte[][] data = new byte[RAW_CAPACITY][];
        int seq = 0;
        int size = 0;

        synchronized void add(long t, byte[] d) {
            int idx = seq % RAW_CAPACITY;
            ts[idx] = t;
            data[idx] = d;
            seq++;
            if (size < RAW_CAPACITY) size++;
        }

        /** 按时间顺序回放全部有效帧 */
        synchronized void replay(FrameVisitor v) {
            int start = seq - size;
            for (int i = 0; i < size; i++) {
                int idx = (start + i) % RAW_CAPACITY;
                v.on(ts[idx], data[idx]);
            }
        }
    }

    /** 回放访问器 */
    interface FrameVisitor {
        void on(long tsMs, byte[] data);
    }

    /** LRU：accessOrder=true，超限时逐出最久未记录的报文 */
    private final LinkedHashMap<Integer, RawRing> rawHistory =
            new LinkedHashMap<>(16, 0.75f, true);

    private CurveDataHub() {
    }

    /**
     * 订阅一个报文下的若干信号。已有同名信号的通道复用其历史缓冲（曲线历史回看），
     * 新信号在通道数上限内新建；超限时新信号被忽略。
     * @return 按传入顺序排列的通道列表（buffer 已在订阅表中）
     */
    public synchronized List<Channel> subscribe(int frameId, List<DbcParser.DbcSignal> signals) {
        List<Channel> channels = subscriptions.containsKey(frameId)
                ? subscriptions.get(frameId) : new ArrayList<>();
        if (signals != null) {
            for (DbcParser.DbcSignal s : signals) {
                if (s == null) continue;
                Channel existing = findChannel(channels, s.name);
                if (existing != null) {
                    if (!channels.contains(existing)) channels.add(existing);
                    continue;
                }
                if (totalChannels >= MAX_CHANNELS) continue;
                Channel ch = new Channel(s, new SeriesBuffer(DEFAULT_CAPACITY));
                channels.add(ch);
                totalChannels++;
            }
        }
        if (!channels.isEmpty()) {
            subscriptions.put(frameId, channels);
        }
        // 曲线历史回看：新创建通道时从原始帧预记录缓冲回填历史（已有数据的复用通道不回填）
        RawRing ring = rawHistory.get(frameId);
        android.util.Log.d(TAG, "subscribe 0x" + Integer.toHexString(frameId)
                + " raw=" + (ring != null ? ring.size : -1));
        if (ring != null) {
            for (Channel ch : channels) {
                if (ch.buffer.size() == 0) {
                    ring.replay((ts, d) -> {
                        try {
                            ch.buffer.add(ts, (float) DbcParser.extractPhysical(d, d.length, ch.signal));
                        } catch (Exception ignored) {
                        }
                    });
                }
            }
        }
        activeCounts.merge(frameId, 1, Integer::sum);
        return new ArrayList<>(channels);
    }

    private static Channel findChannel(List<Channel> channels, String name) {
        for (Channel c : channels) {
            if (c.signal.name.equals(name)) return c;
        }
        return null;
    }

    /**
     * 解除某 frameId 的页面活跃订阅。通道与缓冲保留供历史回看；
     * 同 frameId 多次订阅需配对多次退订，仅当活跃计数归零后才移出活跃表。
     */
    public synchronized void unsubscribe(int frameId) {
        Integer n = activeCounts.get(frameId);
        if (n == null) return;
        if (n <= 1) activeCounts.remove(frameId);
        else activeCounts.put(frameId, n - 1);
    }

    /** 清空全部订阅与缓冲（测试用） */
    public synchronized void clearAll() {
        subscriptions.clear();
        activeCounts.clear();
        totalChannels = 0;
        rawHistory.clear();
    }

    /** 该 frameId 是否有当前页面活跃订阅 */
    public synchronized boolean hasSubscription(int frameId) {
        return activeCounts.containsKey(frameId);
    }

    /**
     * RX 路径入口：每帧调用。命中订阅过（含历史）的 frameId 时逐信号提取物理值写入缓冲；
     * 同时对有 DBC 定义的报文做原始帧预记录（供首次订阅时回填历史）。
     * 线程模型：RX 单线程调用；buffer.add 自同步。
     * @param hasDbc 调用方判断该 frameId 是否有 DBC 报文定义（避免本类依赖 DBC 加载状态）
     */
    public void onFrame(int frameId, byte[] data, int dlc, long tsMs, boolean hasDbc) {
        if (hasDbc) recordRaw(frameId, data, tsMs);
        List<Channel> channels = subscriptions.get(frameId);
        if (channels == null) return;
        for (int i = 0; i < channels.size(); i++) {
            Channel ch = channels.get(i);
            try {
                double v = DbcParser.extractPhysical(data, dlc, ch.signal);
                ch.buffer.add(tsMs, (float) v);
            } catch (Exception ignored) {
                // 单信号解码异常不中断其余信号
            }
        }
    }

    /** 兼容旧签名（无 DBC 预记录） */
    public void onFrame(int frameId, byte[] data, int dlc, long tsMs) {
        onFrame(frameId, data, dlc, tsMs, false);
    }

    private void recordRaw(int frameId, byte[] data, long tsMs) {
        synchronized (rawHistory) {
            RawRing ring = rawHistory.get(frameId);
            if (ring == null) {
                if (rawHistory.size() >= RAW_MAX_IDS) {
                    Integer eldest = rawHistory.keySet().iterator().next();
                    rawHistory.remove(eldest);
                    // 已逐出报文的通道缓冲清空（数据源消失，避免与后续历史错乱）
                    List<Channel> evicted = subscriptions.get(eldest);
                    if (evicted != null) for (Channel ch : evicted) ch.buffer.clear();
                }
                ring = new RawRing();
                rawHistory.put(frameId, ring);
                android.util.Log.d(TAG, "rawHistory new: 0x" + Integer.toHexString(frameId));
            }
            ring.add(tsMs, data != null ? data.clone() : new byte[0]);
        }
    }

    private static final String TAG = "CurveDataHub";
}
