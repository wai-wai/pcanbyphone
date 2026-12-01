package com.smalleryuan.pcan.curve;

import com.smalleryuan.pcan.dbc.DbcParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 信号曲线数据枢纽（进程级单例）。RX 链路唯一入口：
 * processReceivedFrame 每帧调用 {@link #onFrame}，命中订阅的 frameId 时
 * 用 DBC 提取物理值写入对应环形缓冲。曲线页 onResume 订阅 / onDestroy 退订。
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

    private static final CurveDataHub INSTANCE = new CurveDataHub();

    public static CurveDataHub getInstance() {
        return INSTANCE;
    }

    private final Map<Integer, List<Channel>> subscriptions = new HashMap<>();

    private CurveDataHub() {
    }

    /**
     * 订阅一个报文下的若干信号（同 frameId 重复订阅会先清旧再建）。
     * @return 按传入顺序排列的通道列表（buffer 已在订阅表中）
     */
    public synchronized List<Channel> subscribe(int frameId, List<DbcParser.DbcSignal> signals) {
        unsubscribe(frameId);
        List<Channel> channels = new ArrayList<>();
        if (signals != null) {
            for (DbcParser.DbcSignal s : signals) {
                if (s == null) continue;
                Channel ch = new Channel(s, new SeriesBuffer(DEFAULT_CAPACITY));
                channels.add(ch);
            }
        }
        if (!channels.isEmpty()) {
            subscriptions.put(frameId, channels);
        }
        return channels;
    }

    /** 解除某 frameId 全部订阅 */
    public synchronized void unsubscribe(int frameId) {
        subscriptions.remove(frameId);
    }

    /** 清空全部订阅与缓冲（页面销毁/测试用） */
    public synchronized void clearAll() {
        subscriptions.clear();
    }

    /** 当前订阅的 frameId 集合 */
    public synchronized boolean hasSubscription(int frameId) {
        return subscriptions.containsKey(frameId);
    }

    /**
     * RX 路径入口：每帧调用。命中订阅时逐信号提取物理值写入缓冲。
     * 线程模型：RX 单线程调用，Map 只读不加锁；buffer.add 自同步。
     */
    public void onFrame(int frameId, byte[] data, int dlc, long tsMs) {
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
}
