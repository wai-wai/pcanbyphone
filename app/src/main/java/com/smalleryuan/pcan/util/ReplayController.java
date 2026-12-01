package com.smalleryuan.pcan.util;

import java.util.ArrayList;
import java.util.List;

/**
 * 日志回放状态机（纯 Java，可单测）。poll 驱动模型：
 * UI 层以固定间隔（如 10ms）调用 {@link #poll(long)}，传入当前墙钟微秒，
 * 返回此刻应投递的帧列表（按原始时间轴 × 倍速推进）。
 *
 * 时间关系：虚拟已播时长 = (nowUs - baseWallUs) × speed + pausedOffsetUs
 * 帧到期条件：frame.timestampUs ≤ 基准帧时间 + 虚拟已播时长
 */
public final class ReplayController {

    private List<TraceFileCodec.ReplayFrame> frames = new ArrayList<>();
    private int cursor = 0;
    private boolean running = false;
    private boolean paused = false;
    private double speed = 1.0;
    private long baseWallUs = 0;      // start/resume 时的墙钟微秒
    private long pausedElapsedUs = 0; // 暂停时刻累计的虚拟播放时长（未乘 speed 的墙钟差）

    public void setFrames(List<TraceFileCodec.ReplayFrame> frames) {
        stop();
        this.frames = frames != null ? frames : new ArrayList<>();
        this.cursor = 0;
    }

    public int getTotal() {
        return frames.size();
    }

    public int getCursor() {
        return cursor;
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isPaused() {
        return paused;
    }

    public double getSpeed() {
        return speed;
    }

    /** 切换倍速（未运行时直接生效） */
    public void setSpeed(double speed) {
        setSpeed(speed, currentWallUs());
    }

    /** 切换倍速（运行中以 poll 相同时钟基准切速，进度不跳变） */
    public void setSpeed(double speed, long nowUs) {
        if (speed <= 0) return;
        if (running && !paused) {
            pausedElapsedUs += (long) ((nowUs - baseWallUs) * this.speed);
            baseWallUs = nowUs;
        }
        this.speed = speed;
    }

    /** 开始回放（从头）。nowUs 为当前墙钟微秒。 */
    public void start(long nowUs) {
        cursor = 0;
        pausedElapsedUs = 0;
        baseWallUs = nowUs;
        paused = false;
        running = frames.isEmpty() ? false : true;
    }

    public void pause(long nowUs) {
        if (running && !paused) {
            pausedElapsedUs += (long) ((nowUs - baseWallUs) * speed);
            paused = true;
        }
    }

    public void resume(long nowUs) {
        if (running && paused) {
            baseWallUs = nowUs;
            paused = false;
        }
    }

    public void stop() {
        running = false;
        paused = false;
        cursor = 0;
        pausedElapsedUs = 0;
    }

    /**
     * 投递当前到期的所有帧（顺序返回，游标前移）。
     * @param nowUs 当前墙钟微秒
     * @return 到期帧列表；回放未运行或已播完返回空列表
     */
    public List<TraceFileCodec.ReplayFrame> poll(long nowUs) {
        List<TraceFileCodec.ReplayFrame> due = new ArrayList<>();
        if (!running || paused || cursor >= frames.size()) return due;
        long wallDelta = pausedElapsedUs + (long) ((nowUs - baseWallUs) * speed);
        // 时间轴已归一化（首帧 ts=0），deadline 即虚拟已播时长
        long deadlineUs = wallDelta;
        while (cursor < frames.size() && frames.get(cursor).timestampUs <= deadlineUs) {
            due.add(frames.get(cursor));
            cursor++;
        }
        return due;
    }

    /** 回放进度 0~100 */
    public int getProgressPercent() {
        if (frames.isEmpty()) return 0;
        return Math.min(100, (int) (cursor * 100L / frames.size()));
    }

    private static long currentWallUs() {
        return System.nanoTime() / 1000;
    }
}
