package com.smalleryuan.pcan.device;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * ZLG USBCAN-II RX 字节流分帧器（纯逻辑，可 JVM 单测）。
 *
 * 设备按 19B/帧上报（实测逐帧 URB），但 Android USB 栈可能合并/截断传输，
 * bulkTransfer 单次返回的字节长度不保证是 19 的倍数。本类跨读缓存残留字节，
 * 拼接出完整 19B 帧后交给调用方，避免直接丢弃残留导致持续帧错位失步。
 *
 * 用法：open() 时 clear() 重置；每次 bulkTransfer 后 feed(buf, len) 取帧列表。
 */
public final class ZlgRxStream {

    /** 残留字节缓存上限（正常场景 ≤18B；超限视为协议异常，丢弃防内存膨胀） */
    private static final int MAX_PENDING = 4096;

    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private long droppedBytes;

    /**
     * 喂入一次 USB 读到的数据，返回所有完整帧（每个元素恰为 19B 的一帧副本）。
     * 长度非 19 倍数时，尾部残留保留到下次拼接。
     */
    public synchronized List<byte[]> feed(byte[] buf, int len) {
        List<byte[]> out = new ArrayList<>();
        if (buf == null || len <= 0) return out;

        if (pending.size() + len > MAX_PENDING) {
            // 协议异常防护：清空重来，避免坏流无限积压
            droppedBytes += pending.size() + len;
            pending.reset();
            return out;
        }

        pending.write(buf, 0, len);
        byte[] all = pending.toByteArray();
        int frames = all.length / ZlgFrameCodec.FRAME_SIZE;
        int residueStart = frames * ZlgFrameCodec.FRAME_SIZE;

        for (int i = 0; i < frames; i++) {
            byte[] f = new byte[ZlgFrameCodec.FRAME_SIZE];
            System.arraycopy(all, i * ZlgFrameCodec.FRAME_SIZE, f, 0, ZlgFrameCodec.FRAME_SIZE);
            out.add(f);
        }

        pending.reset();
        if (all.length > residueStart) {
            pending.write(all, residueStart, all.length - residueStart);
        }
        return out;
    }

    /** 当前缓存中的残留字节数（0 = 已对齐无残留） */
    public synchronized int pendingSize() {
        return pending.size();
    }

    /** 协议异常防护累计丢弃的字节数（诊断用） */
    public synchronized long getDroppedBytes() {
        return droppedBytes;
    }

    /** 重置状态（open/close 时调用，丢弃上一会话残留） */
    public synchronized void clear() {
        pending.reset();
        droppedBytes = 0;
    }
}
