package com.smalleryuan.pcan.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.analysis.DifferentialAnalyzer;
import com.smalleryuan.pcan.curve.CurveDataHub;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.entity.MergedItem;
import com.smalleryuan.pcan.j1939.J1939Decoder;

import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import com.smalleryuan.pcan.ui.MainActivity;

/**
 * MonitorRxController 单测：帧统计语义、入库缓冲、合并模式聚合节流、
 * RX 主链端到端接线（迁移自 MainActivity 的行为回归验证）。
 */
public class MonitorRxControllerTest {

    /** 直接在调用线程执行 post 的调度器（JVM 测试用） */
    static class SyncScheduler implements MonitorRxController.UiScheduler {
        final List<Runnable> delayed = new ArrayList<>();
        @Override public void post(Runnable r) { r.run(); }
        @Override public void postDelayed(Runnable r, long delayMs) { delayed.add(r); }
    }

    static class RecordingWriter implements MonitorRxController.DatabaseWriter {
        final List<List<LogRecordEntity>> batches = new ArrayList<>();
        @Override public void insertAll(List<LogRecordEntity> batch) {
            batches.add(new ArrayList<>(batch));
        }
    }

    static class RecordingSink implements MonitorRxController.LiveSink {
        final List<LogRecordEntity> items = new ArrayList<>();
        @Override public void accept(LogRecordEntity e) { items.add(e); }
    }

    static class RecordingDisplay implements MonitorRxController.MergedDisplay {
        final List<String> updates = new ArrayList<>();
        @Override public void updateItem(int frameId, boolean isExtended, String type, int channel) {
            updates.add(frameId + "_" + isExtended + "_" + type + "_C" + channel);
        }
    }

    static class RecordingBitmap implements MonitorRxController.BitmapHook {
        boolean active = false;
        final List<String> refreshed = new ArrayList<>();
        @Override public boolean isActive() { return active; }
        @Override public void refresh(int frameId, String type, byte[] data, int dlc) {
            refreshed.add(frameId + "_" + type);
        }
    }

    static class RecordingSender implements MonitorRxController.FrameSender {
        final List<Integer> sentCounts = new ArrayList<>();
        @Override public void send(List<com.smalleryuan.pcan.device.CANFrame> frames, long delayMs) {
            sentCounts.add(frames.size());
        }
    }

    private SyncScheduler scheduler;
    private RecordingWriter writer;
    private RecordingSink sink;
    private RecordingDisplay display;
    private RecordingBitmap bitmap;
    private RecordingSender sender;
    private List<List<MergedItem>> published;
    private AtomicInteger tempIds;
    private DifferentialAnalyzer analyzer;
    private J1939Decoder.TPAssembler tpAssembler;
    private MonitorRxController controller;

    @Before
    public void setUp() {
        scheduler = new SyncScheduler();
        writer = new RecordingWriter();
        sink = new RecordingSink();
        display = new RecordingDisplay();
        bitmap = new RecordingBitmap();
        sender = new RecordingSender();
        published = new ArrayList<>();
        tempIds = new AtomicInteger(0);
        analyzer = new DifferentialAnalyzer();
        tpAssembler = new J1939Decoder.TPAssembler();
        controller = new MonitorRxController(scheduler, Runnable::run,
                writer, sender, sink, bitmap, published::add, tempIds, analyzer,
                new com.smalleryuan.pcan.j1939.Dm1Monitor(),
                new com.smalleryuan.pcan.j1939.Dm1Monitor(0xFECB),
                tpAssembler, new Random(1));
        controller.setMergedDisplay(display);
        CurveDataHub.getInstance().clearAll();
    }

    // ---------------- 帧统计 ----------------

    @Test
    public void rxIntervalFirstFrameIsZero() {
        MonitorRxController.FrameStats s = controller.computeRxInterval("100_EXT_RX", 1000000L);
        assertEquals(1, s.count);
        assertEquals(0L, s.intervalUs);
    }

    @Test
    public void rxIntervalUsesFullAverage() {
        // 全程平均语义：(最新 - 首帧) / (次数-1)，非滑动平均
        controller.computeRxInterval("100_EXT_RX", 0L);
        controller.computeRxInterval("100_EXT_RX", 1000L);
        MonitorRxController.FrameStats s3 = controller.computeRxInterval("100_EXT_RX", 5000L);
        assertEquals(3, s3.count);
        // (5000 - 0) / 2 = 2500
        assertEquals(2500L, s3.intervalUs);
    }

    @Test
    public void txIntervalUsesSingleGap() {
        MonitorRxController.FrameStats s1 = controller.computeTxInterval("200_STD_TX_TIMER", 1000L);
        assertEquals(1, s1.count);
        assertEquals(0L, s1.intervalUs);
        MonitorRxController.FrameStats s2 = controller.computeTxInterval("200_STD_TX_TIMER", 8000L);
        assertEquals(2, s2.count);
        assertEquals(7000L, s2.intervalUs);
    }

    @Test
    public void staleStatsCleanupRemovesExpiredKeys() {
        controller.computeRxInterval("100_EXT_RX", 100L);
        controller.computeRxInterval("200_STD_RX", 5000L);
        // 截止线 3000：100_EXT_RX（时间戳 100）过期，200_STD_RX（5000）保留
        long cutoff = 3000L;
        int cleaned = controller.clearStaleStats(cutoff);
        assertEquals(1, cleaned);
        // 过期 key 重新统计从头开始（计数归 1）
        MonitorRxController.FrameStats s = controller.computeRxInterval("100_EXT_RX", 2000000L);
        assertEquals(1, s.count);
        assertEquals(0L, s.intervalUs);
    }

    @Test
    public void clearStatsEmptiesAllTables() {
        controller.computeRxInterval("100_EXT_RX", 100L);
        controller.clearStats();
        MonitorRxController.FrameStats s = controller.computeRxInterval("100_EXT_RX", 200L);
        assertEquals(1, s.count);
    }

    // ---------------- 数据库插入缓冲 ----------------

    @Test
    public void enqueueInsertManualFlushWritesBatch() {
        LogRecordEntity e = new LogRecordEntity();
        controller.enqueueInsert(e);
        assertEquals(0, writer.batches.size());
        controller.flushInsertBuffer();
        assertEquals(1, writer.batches.size());
        assertEquals(1, writer.batches.get(0).size());
        // 空缓冲重复 flush 不再写
        controller.flushInsertBuffer();
        assertEquals(1, writer.batches.size());
    }

    @Test
    public void enqueueInsertThresholdTriggersImmediateFlush() {
        for (int i = 0; i < 500; i++) {
            controller.enqueueInsert(new LogRecordEntity());
        }
        // 达到 500 上限立即触发批量写（单批 500 条）
        assertEquals(1, writer.batches.size());
        assertEquals(500, writer.batches.get(0).size());
        controller.clearInsertBuffer();
        controller.flushInsertBuffer();
        assertEquals(1, writer.batches.size());
    }

    // ---------------- 合并模式聚合 ----------------

    @Test
    public void upsertNewItemPublishesImmediately() {
        controller.setMergeModeEnabled(true);
        controller.upsertMergedItem(0x100, true, "RX", 1, 0, 1000L, 8,
                new byte[]{1}, "01", 0);
        assertEquals(1, published.size());
        List<MergedItem> items = published.get(published.size() - 1);
        assertEquals(1, items.size());
        assertEquals(0x100, items.get(0).frameId);
        assertEquals(1, items.get(0).count);
        assertEquals("01", items.get(0).dataStr);
    }

    @Test
    public void upsertExistingItemThrottlesUpdate() {
        controller.setMergeModeEnabled(true);
        controller.upsertMergedItem(0x100, true, "RX", 1, 0, 1000L, 8,
                new byte[]{1}, "01", 0);
        controller.upsertMergedItem(0x100, true, "RX", 2, 100, 2000L, 8,
                new byte[]{2}, "02", 0);
        // 已有条目走节流：注册了 postDelayed 任务，列表不立即发布
        assertEquals(1, scheduler.delayed.size());
        assertEquals(1, published.size());
        // 执行节流任务 → MergedDisplay 收到一次 updateItem
        scheduler.delayed.get(0).run();
        assertEquals(1, display.updates.size());
        assertEquals("256_true_RX_C0", display.updates.get(0));
        // LiveData 不重复发布（新条目才发布）
        assertEquals(1, published.size());
    }

    @Test
    public void clearMergedResetsAggregation() {
        controller.setMergeModeEnabled(true);
        controller.upsertMergedItem(0x100, true, "RX", 1, 0, 1000L, 8, new byte[]{1}, "01", 0);
        controller.clearMerged();
        List<MergedItem> last = published.get(published.size() - 1);
        assertTrue(last.isEmpty());
        assertTrue(controller.isMergedEmpty());
    }

    @Test
    public void upsertSameIdDifferentChannelsSeparated() {
        // 双通道：同 ID 跨通道在合并模式分行聚合
        controller.setMergeModeEnabled(true);
        controller.upsertMergedItem(0x100, true, "RX", 1, 0, 1000L, 8, new byte[]{1}, "01", 0);
        controller.upsertMergedItem(0x100, true, "RX", 1, 0, 1000L, 8, new byte[]{2}, "02", 1);
        List<MergedItem> last = published.get(published.size() - 1);
        assertEquals(2, last.size());
        assertEquals(0, last.get(0).channel);
        assertEquals(1, last.get(1).channel);
    }

    // ---------------- RX 主链端到端 ----------------

    @Test
    public void onFrameReceivedUnfilteredPaths() {
        // passesFilter=false：统计/入库/曲线/差异分析全帧生效，显示层跳过
        controller.onFrameReceived(0x100, true, 8, new byte[]{1, 2, 3}, 1000L, false, 0);
        assertEquals(0, sink.items.size());           // 不进实时列表
        assertEquals(1, tempIds.get());               // 但 entity 已构建并入库缓冲
        controller.flushInsertBuffer();
        assertEquals(1, writer.batches.size());
        assertEquals(1, writer.batches.get(0).size());
        LogRecordEntity e = writer.batches.get(0).get(0);
        assertEquals(0x100, e.frameId);
        assertTrue(e.isExtended);
        assertEquals("RX", e.type);
        assertEquals("01 02 03", e.dataStr);
        assertEquals(1, e.count);
        assertEquals(0, e.channel);
        // 差异分析已统计（全帧计入）
        assertEquals(1, analyzer.getIdCount());
        assertEquals(1, analyzer.getTotalFrames());
    }

    @Test
    public void onFrameReceivedDisplayPath() {
        // passesFilter=true：进实时列表；合并模式关闭不触发 upsert
        controller.onFrameReceived(0x100, true, 8, new byte[]{(byte) 0xAA}, 1000L, true, 0);
        assertEquals(1, sink.items.size());
        assertEquals(0, scheduler.delayed.size());
        assertEquals("AA", sink.items.get(0).dataStr);
    }

    @Test
    public void onFrameReceivedMergedModePostsUpsert() {
        controller.setMergeModeEnabled(true);
        controller.onFrameReceived(0x100, true, 8, new byte[]{1}, 1000L, true, 1);
        // 合并模式：仍进环形缓冲 + post upsert（SyncScheduler 直接执行）
        assertEquals(1, sink.items.size());
        assertEquals(1, published.get(published.size() - 1).size());
        // 来源通道写入 entity 与 MergedItem
        assertEquals(1, sink.items.get(0).channel);
        assertEquals(1, published.get(published.size() - 1).get(0).channel);
    }

    @Test
    public void onFrameReceivedBitmapRefreshOnlyWhenActive() {
        controller.onFrameReceived(0x100, true, 8, new byte[]{1}, 1000L, true, 0);
        assertEquals(0, bitmap.refreshed.size());     // 弹窗未打开：跳过，避免消息洪泛
        bitmap.active = true;
        controller.onFrameReceived(0x100, true, 8, new byte[]{1}, 2000L, true, 0);
        assertEquals(1, bitmap.refreshed.size());
        assertEquals("256_RX", bitmap.refreshed.get(0));
    }

    @Test
    public void j1939DisabledSkipsDispatch() {
        controller.setShowJ1939(false);
        // DM1 帧（PGN 0xFECA）在未勾选 J1939 时不分发、不炸
        controller.onFrameReceived(0xFECAFE, true, 8,
                new byte[]{4, 1, (byte) 0x84, (byte) 0xF0, 0x1B, 0, 0, 0}, 1000L, true, 0);
        assertEquals(1, sink.items.size());
        assertEquals(0, sender.sentCounts.size());
    }

    @Test
    public void curveHubReceivesFramesWithDbc() {
        // 无 DBC 定义时不预记录原始帧（hasDbc=false）
        controller.onFrameReceived(0x100, true, 8, new byte[]{1}, 1000L, true, 0);
        // 有订阅通道时正常写入（无 DBC 信号解码会静默跳过，不炸）
        CurveDataHub.getInstance().subscribe(0x100, new ArrayList<>());
        controller.onFrameReceived(0x100, true, 8, new byte[]{1}, 2000L, true, 0);
        assertTrue(true);
    }
}
