package com.smalleryuan.pcan.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

/**
 * ZlgRxStream 单测：覆盖 USB 栈合并/截断场景下的跨读拼接。
 */
public class ZlgRxStreamTest {

    /** 构造一帧合法 19B（flags=0x88 扩展帧，ID 0x123） */
    private static byte[] frame(int seq) {
        byte[] f = new byte[ZlgFrameCodec.FRAME_SIZE];
        f[6] = (byte) 0x88;
        int rawId = 0x123 << 3;
        f[7] = (byte) rawId;
        f[8] = (byte) (rawId >> 8);
        f[11] = (byte) seq;
        return f;
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] all = new byte[a.length + b.length];
        System.arraycopy(a, 0, all, 0, a.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    @Test
    public void feed_alignedFrames_noPending() {
        ZlgRxStream s = new ZlgRxStream();
        byte[] data = join(join(frame(1), frame(2)), frame(3));  // 57B = 3 帧
        List<byte[]> out = s.feed(data, data.length);
        assertEquals(3, out.size());
        assertEquals(0, s.pendingSize());
        assertEquals(1, out.get(0)[11]);
        assertEquals(3, out.get(2)[11]);
    }

    @Test
    public void feed_splitAcrossReads_pendingThenComplete() {
        ZlgRxStream s = new ZlgRxStream();
        // 第一次读 25B = 1 帧 + 6B 残留
        byte[] first = new byte[25];
        System.arraycopy(frame(1), 0, first, 0, 19);
        System.arraycopy(frame(2), 0, first, 19, 6);
        List<byte[]> out1 = s.feed(first, first.length);
        assertEquals(1, out1.size());
        assertEquals(6, s.pendingSize());

        // 第二次读 13B 补齐第二帧
        byte[] second = new byte[13];
        System.arraycopy(frame(2), 6, second, 0, 13);
        List<byte[]> out2 = s.feed(second, second.length);
        assertEquals(1, out2.size());
        assertEquals(0, s.pendingSize());
        assertEquals(2, out2.get(0)[11]);  // 拼出的帧与原始一致
    }

    @Test
    public void feed_singleBytes_dripFeed() {
        ZlgRxStream s = new ZlgRxStream();
        byte[] f = frame(7);
        int got = 0;
        for (int i = 0; i < f.length; i++) {
            got += s.feed(new byte[]{f[i]}, 1).size();
        }
        assertEquals(1, got);
        assertEquals(0, s.pendingSize());
    }

    @Test
    public void feed_emptyAndNull_noSideEffects() {
        ZlgRxStream s = new ZlgRxStream();
        assertTrue(s.feed(new byte[0], 0).isEmpty());
        assertTrue(s.feed(null, -1).isEmpty());
        assertEquals(0, s.pendingSize());
    }

    @Test
    public void feed_oversizedJunk_droppedAndReset() {
        ZlgRxStream s = new ZlgRxStream();
        // 超 4096B 上限的坏流：丢弃且不抛异常
        byte[] junk = new byte[5000];
        assertTrue(s.feed(junk, junk.length).isEmpty());
        assertEquals(0, s.pendingSize());
        assertTrue(s.getDroppedBytes() >= 5000);
        // 丢弃后恢复正常工作
        List<byte[]> out = s.feed(frame(1), ZlgFrameCodec.FRAME_SIZE);
        assertEquals(1, out.size());
    }

    @Test
    public void clear_resetsState() {
        ZlgRxStream s = new ZlgRxStream();
        byte[] part = new byte[10];
        s.feed(part, part.length);
        assertEquals(10, s.pendingSize());
        s.clear();
        assertEquals(0, s.pendingSize());
        // 清空后旧残留不与新数据拼接
        byte[] full = frame(1);
        assertEquals(1, s.feed(full, full.length).size());
    }

    @Test
    public void feed_framesSurviveStreamRoundTrip() {
        ZlgRxStream s = new ZlgRxStream();
        // 两帧连发，第二帧尾部截断到下次
        byte[] data = join(frame(1), frame(2));
        List<byte[]> out1 = s.feed(data, 30);   // 30B = 1 帧 + 11B
        List<byte[]> out2 = s.feed(data, 30);   // 再喂 30B：补齐第 2 帧 + 1 帧 + 10B 残留
        assertEquals(1, out1.size());
        assertEquals(2, out2.size());
        assertEquals(3, s.pendingSize());  // 11+30=41B → 2 帧(38B) + 残留 3B
    }
}
