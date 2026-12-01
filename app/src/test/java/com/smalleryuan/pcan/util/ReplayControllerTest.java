package com.smalleryuan.pcan.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.util.ReplayController;
import com.smalleryuan.pcan.util.TraceFileCodec;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 回放状态机测试：poll 驱动、倍速、暂停/恢复、切速不跳变 */
public class ReplayControllerTest {

    private List<TraceFileCodec.ReplayFrame> frames(long... tsUs) {
        List<TraceFileCodec.ReplayFrame> list = new ArrayList<>();
        for (long t : tsUs) {
            list.add(new TraceFileCodec.ReplayFrame(t, 0x123, false, false, 1, new byte[]{1}));
        }
        return list;
    }

    @Test
    public void poll_deliversFramesInTimelineOrder() {
        ReplayController rc = new ReplayController();
        rc.setFrames(frames(0, 100_000, 250_000));
        rc.start(1_000_000);

        // 墙钟 +50ms → 虚拟时长 50ms → 首帧(t=0)到期
        List<TraceFileCodec.ReplayFrame> due = rc.poll(1_050_000);
        assertEquals(1, due.size());

        // +100ms（累计 150ms）→ 第二帧(t=100ms)到期
        due = rc.poll(1_150_000);
        assertEquals(1, due.size());

        // +90ms（累计 240ms）→ 第三帧(t=250ms)未到期
        due = rc.poll(1_240_000);
        assertEquals(0, due.size());

        // +20ms（累计 260ms）→ 第三帧到期
        due = rc.poll(1_260_000);
        assertEquals(1, due.size());
        assertEquals(3, rc.getCursor());
        assertEquals(100, rc.getProgressPercent());
    }

    @Test
    public void speedMultipliesTimeline() {
        ReplayController rc = new ReplayController();
        rc.setFrames(frames(0, 1_000_000, 2_000_000));
        rc.setSpeed(5.0);
        rc.start(0);

        // 墙钟 300ms × 5 = 虚拟 1.5s → 前两帧到期
        List<TraceFileCodec.ReplayFrame> due = rc.poll(300_000);
        assertEquals(2, due.size());
        // 墙钟 500ms × 5 = 虚拟 2.5s → 全部到期
        due = rc.poll(500_000);
        assertEquals(1, due.size());
        assertEquals(3, rc.getCursor());
    }

    @Test
    public void pauseResumeKeepsProgress() {
        ReplayController rc = new ReplayController();
        rc.setFrames(frames(0, 100_000, 1_000_000));
        rc.start(0);

        rc.poll(100_000); // 播完第一、二帧（虚拟 100ms）
        assertEquals(2, rc.getCursor());

        rc.pause(200_000); // 暂停时虚拟累计 100ms（wall 200ms - base 0，乘 1x=100ms？）
        // 注：pause(200_000) 时 elapsed=200ms×1x，之前 poll 已把前两帧投出，暂停累计不影响已投帧
        assertTrue(rc.isPaused());
        assertEquals(0, rc.poll(1_000_000).size()); // 暂停期间无投递

        rc.resume(2_000_000); // 从暂停点继续
        assertFalse(rc.isPaused());
        // resume 后墙钟差 0 → 无新帧
        assertEquals(0, rc.poll(2_000_000).size());
        // +900ms 虚拟 → 第三帧(t=1000ms)到期（暂停期间累计 elapsed ≥ 100ms 已在 pause 时计入）
        List<TraceFileCodec.ReplayFrame> due = rc.poll(2_900_000);
        assertEquals(1, due.size());
        assertEquals(3, rc.getCursor());
    }

    @Test
    public void speedChangeKeepsProgress() {
        ReplayController rc = new ReplayController();
        rc.setFrames(frames(0, 500_000, 1_500_000));
        rc.start(0);

        rc.poll(400_000); // 虚拟 400ms
        rc.setSpeed(2.0, 400_000); // 切 2x：已播 400ms 保留为基数
        assertEquals(2.0, rc.getSpeed(), 0.001);

        // 切速后墙钟走 50ms → 虚拟 400+100=500ms → 第二帧(t=500ms)到期
        List<TraceFileCodec.ReplayFrame> due = rc.poll(450_000);
        assertEquals(1, due.size());
    }

    @Test
    public void stopResetsState() {
        ReplayController rc = new ReplayController();
        rc.setFrames(frames(0, 100_000));
        rc.start(0);
        rc.poll(100_000);
        assertTrue(rc.isRunning());
        rc.stop();
        assertFalse(rc.isRunning());
        assertEquals(0, rc.getCursor());
        assertEquals(0, rc.getProgressPercent());
        assertEquals(0, rc.poll(Long.MAX_VALUE).size());
    }

    @Test
    public void emptyFramesDoesNotStart() {
        ReplayController rc = new ReplayController();
        rc.setFrames(new ArrayList<>());
        rc.start(0);
        assertFalse(rc.isRunning());
    }
}
