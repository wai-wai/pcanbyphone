package com.smalleryuan.pcan.ui;

import android.util.Log;

import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANDeviceHolder;
import com.smalleryuan.pcan.device.TimerManager;
import com.smalleryuan.pcan.analysis.DifferentialAnalyzer;
import com.smalleryuan.pcan.curve.CurveDataHub;
import com.smalleryuan.pcan.dbc.DbcHolder;
import com.smalleryuan.pcan.dbc.DbcParser;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.entity.MergedItem;
import com.smalleryuan.pcan.j1939.AddressManager;
import com.smalleryuan.pcan.j1939.Dm1Monitor;
import com.smalleryuan.pcan.j1939.J1939Decoder;
import com.smalleryuan.pcan.j1939.J1939Encoder;
import com.smalleryuan.pcan.j1939.TPSender;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.ui.SendActivity;

/**
 * RX 数据编排主链控制器（技术债第三步，自 MainActivity 迁出）。
 * 职责：RX 帧统计（间隔/计数）、日志实体构建与批量入库缓冲、
 * 信号曲线/差异分析挂钩、合并模式聚合（upsert + 节流刷新）、
 * J1939 分发（地址表/本机网络管理/TP 重组与流控/DM1-DM2 监控）、位图弹窗刷新转发。
 * TX 帧显示路径仍在 MainActivity，共用本类的统计表与合并聚合。
 * 显示层（liveBuffer/列表适配器）通过回调接口解耦。
 */
public class MonitorRxController {

    private static final String TAG = "PCAN-Rx";

    // ---------------- 回调接口（显示层解耦） ----------------

    /** UI 调度（抽象 android.os.Handler，便于 JVM 单测直接执行） */
    public interface UiScheduler {
        void post(Runnable r);
        void postDelayed(Runnable r, long delayMs);
    }

    /** 日志数据库批量写入 */
    public interface DatabaseWriter {
        void insertAll(List<LogRecordEntity> batch);
    }

    /** J1939 应答帧写出（随机延时，走 MainActivity.writeJ1939Frames） */
    public interface FrameSender {
        void send(List<CANFrame> frames, long delayMs);
    }

    /** 非合并模式实时列表接收（liveBuffer::add） */
    public interface LiveSink {
        void accept(LogRecordEntity e);
    }

    /** 合并模式节流刷新回调（mergedAdapter::updateItem） */
    public interface MergedDisplay {
        void updateItem(int frameId, boolean isExtended, String type, int channel);
    }

    /** 位图弹窗刷新转发 */
    public interface BitmapHook {
        boolean isActive();
        void refresh(int frameId, String type, byte[] data, int dlc);
    }

    /** 合并列表发布（生产实现为 LiveData.setValue，测试可替换为直接收集） */
    public interface MergedPublisher {
        void publish(List<MergedItem> items);
    }

    /** 帧统计结果（计数 + 间隔微秒） */
    public static final class FrameStats {
        public final int count;
        public final long intervalUs;
        FrameStats(int count, long intervalUs) {
            this.count = count;
            this.intervalUs = intervalUs;
        }
    }

    // ---------------- 依赖 ----------------

    private final UiScheduler uiScheduler;
    private final Executor dbExecutor;
    private final DatabaseWriter dbWriter;
    private final FrameSender frameSender;
    private final LiveSink liveSink;
    private final BitmapHook bitmapHook;
    private final MergedPublisher mergedPublisher;
    private final AtomicInteger tempIdGenerator;
    private final DifferentialAnalyzer differentialAnalyzer;
    private final Dm1Monitor dm1Monitor;
    private final Dm1Monitor dm2History;
    private final J1939Decoder.TPAssembler tpAssembler;
    private final Random j1939Random;

    /** 合并模式节流刷新回调（列表适配器创建后延迟绑定） */
    private volatile MergedDisplay mergedDisplay;

    // ---------------- RX/TX 共用开关（由复选框监听同步） ----------------

    private volatile boolean mergeModeEnabled = false;
    private volatile boolean showJ1939 = false;

    // ---------------- 帧统计（RX/TX 共用，ConcurrentHashMap 线程安全） ----------------

    private final Map<String, Long> lastFrameNanos = new ConcurrentHashMap<>();
    private final Map<String, Long> firstFrameUs = new ConcurrentHashMap<>();
    private final Map<String, Integer> frameCounts = new ConcurrentHashMap<>();

    // ---------------- 数据库插入缓冲 ----------------

    private final List<LogRecordEntity> insertBuffer = new ArrayList<>();
    private final Object insertBufferLock = new Object();
    private static final long INSERT_FLUSH_INTERVAL_MS = 500; // 每 500ms 批量插入一次，平衡实时性和性能
    private static final int INSERT_BUFFER_MAX_SIZE = 500; // 缓冲上限，超过立即 flush，防止内存溢出

    // ---------------- 合并模式聚合（仅 UI 线程访问） ----------------

    private final Map<String, MergedItem> mergedItems = new LinkedHashMap<>();
    private final Set<String> pendingMergedUpdates = new HashSet<>();
    private boolean mergedRefreshScheduled = false;
    private static final long MERGED_REFRESH_INTERVAL_MS = 100; // 合并模式下最高 10fps 刷新
    private final Runnable mergedRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            mergedRefreshScheduled = false;
            if (!mergeModeEnabled || pendingMergedUpdates.isEmpty()) return;
            Set<String> updates = new HashSet<>(pendingMergedUpdates);
            pendingMergedUpdates.clear();
            MergedDisplay display = mergedDisplay;
            if (display == null) return;
            for (String key : updates) {
                // key 格式：frameId_EXT|STD_RX_C<ch>（MergedItem.makeKey）
                String[] parts = key.split("_");
                if (parts.length < 4) continue;
                try {
                    int frameId = Integer.parseInt(parts[0]);
                    boolean isExtended = "EXT".equals(parts[1]);
                    String type = parts[2];
                    int ch = Integer.parseInt(parts[3].startsWith("C") ? parts[3].substring(1) : "0");
                    display.updateItem(frameId, isExtended, type, ch);
                } catch (NumberFormatException ignored) {}
            }
        }
    };

    public MonitorRxController(UiScheduler uiScheduler,
                               Executor dbExecutor,
                               DatabaseWriter dbWriter,
                               FrameSender frameSender,
                               LiveSink liveSink,
                               BitmapHook bitmapHook,
                               MergedPublisher mergedPublisher,
                               AtomicInteger tempIdGenerator,
                               DifferentialAnalyzer differentialAnalyzer,
                               Dm1Monitor dm1Monitor,
                               Dm1Monitor dm2History,
                               J1939Decoder.TPAssembler tpAssembler,
                               Random j1939Random) {
        this.uiScheduler = uiScheduler;
        this.dbExecutor = dbExecutor;
        this.dbWriter = dbWriter;
        this.frameSender = frameSender;
        this.liveSink = liveSink;
        this.bitmapHook = bitmapHook;
        this.mergedPublisher = mergedPublisher;
        this.tempIdGenerator = tempIdGenerator;
        this.differentialAnalyzer = differentialAnalyzer;
        this.dm1Monitor = dm1Monitor;
        this.dm2History = dm2History;
        this.tpAssembler = tpAssembler;
        this.j1939Random = j1939Random;
    }

    // ---------------- 开关与延迟绑定 ----------------

    public void setMergeModeEnabled(boolean enabled) {
        this.mergeModeEnabled = enabled;
    }

    public void setShowJ1939(boolean enabled) {
        this.showJ1939 = enabled;
    }

    public void setMergedDisplay(MergedDisplay display) {
        this.mergedDisplay = display;
    }

    // ---------------- 帧统计（RX/TX 共用） ----------------

    /**
     * RX 统计：间隔显示用全程平均周期 (最新帧时间 - 首帧时间) / (次数-1)。
     * XCAN 固件的时间戳是 USB 打包时刻而非总线接收时刻，且帧以 burst 方式批量发送，
     * 单帧间隔和滑动平均都会严重失真；全程平均对打包节奏免疫，与 PCAN 参考软件
     * 的"周期"列语义一致
     */
    public FrameStats computeRxInterval(String tsKey, long timestampUs) {
        lastFrameNanos.put(tsKey, timestampUs);
        Long firstUs = firstFrameUs.get(tsKey);
        if (firstUs == null) {
            firstFrameUs.put(tsKey, timestampUs);
            firstUs = timestampUs;
        }
        Integer prevCountBoxed = frameCounts.get(tsKey);
        int prevCount = prevCountBoxed == null ? 0 : prevCountBoxed;
        // 当前帧是第 prevCount+1 帧，帧间间隔共 prevCount 个
        long intervalUs = prevCount >= 1 ? (timestampUs - firstUs) / prevCount : 0L;
        int curCount = prevCount + 1;
        frameCounts.put(tsKey, curCount);
        return new FrameStats(curCount, intervalUs);
    }

    /** TX 统计：单次间隔（与上次发送时刻差） */
    public FrameStats computeTxInterval(String tsKey, long nowUs) {
        Long lastUs = lastFrameNanos.get(tsKey);
        long intervalUs = (lastUs != null) ? (nowUs - lastUs) : 0L;
        lastFrameNanos.put(tsKey, nowUs);
        Integer curCount = frameCounts.get(tsKey);
        if (curCount == null) curCount = 0;
        curCount = curCount + 1;
        frameCounts.put(tsKey, curCount);
        return new FrameStats(curCount, intervalUs);
    }

    /** 清空全部帧统计（清空日志按钮） */
    public void clearStats() {
        lastFrameNanos.clear();
        firstFrameUs.clear();
        frameCounts.clear();
    }

    /**
     * 清理过期统计 key（10 分钟未更新），防止内存无限增长。
     * @return 清理的 key 数
     */
    public int clearStaleStats(long staleCutoff) {
        java.util.Iterator<Map.Entry<String, Long>> iter = lastFrameNanos.entrySet().iterator();
        int cleanedCount = 0;
        while (iter.hasNext()) {
            Map.Entry<String, Long> entry = iter.next();
            if (entry.getValue() < staleCutoff) {
                iter.remove();
                frameCounts.remove(entry.getKey());
                firstFrameUs.remove(entry.getKey());
                cleanedCount++;
            }
        }
        return cleanedCount;
    }

    // ---------------- RX 主链 ----------------

    /**
     * RX 帧处理入口（原 MainActivity.processReceivedFrame，RX 线程/回放线程调用）。
     * @param passesFilter 显示层过滤结果（只影响实时显示，统计/入库/曲线/差异分析全帧生效）
     * @param channel 来源通道（多通道设备 USBCAN-II ch0/ch1；单通道/回放/注入恒 0）
     */
    public void onFrameReceived(int fId, boolean fExt, int fDlc, byte[] fData, long timestampUs,
                                boolean passesFilter, int channel) {
        long nowMs = System.currentTimeMillis();
        String tsKey = fId + "_" + (fExt ? "EXT" : "STD") + "_C" + channel + "_RX";

        FrameStats stats = computeRxInterval(tsKey, timestampUs);
        int curCount = stats.count;
        long intervalUs = stats.intervalUs;

        // 每帧必做：数据 hex 只在 RX 线程算一次，UI 侧复用
        byte[] safeData = fData != null ? fData : new byte[0];
        String dataStr = bytesToHexString(safeData);

        LogRecordEntity entity = new LogRecordEntity();
        entity.tempId = tempIdGenerator.incrementAndGet(); // 临时 ID，保证 DiffUtil 能区分不同帧
        entity.frameId = fId;
        entity.isExtended = fExt;
        entity.isRtr = false;
        entity.dlc = fDlc;
        entity.data = safeData;
        entity.dataStr = dataStr;
        entity.timestamp = nowMs;
        entity.type = "RX";
        entity.count = curCount;
        entity.interval = intervalUs;
        entity.isStale = false;
        entity.isMerged = mergeModeEnabled;
        entity.channel = channel;
        entity.createdAt = nowMs;

        // 全帧入库：被过滤的帧也写数据库（导出/历史可查完整数据），只是不进实时显示
        enqueueInsert(entity);

        // 信号曲线采样（订阅了该 ID 时提取 DBC 物理值，独立于过滤）
        // hasDbc=true 时同时预记录原始帧，供曲线页首次订阅时回填历史（历史回看）
        DbcParser.DbcFile dbcFile0 = DbcHolder.get();
        boolean hasDbcDef = dbcFile0 != null && dbcFile0.find(fId) != null;
        CurveDataHub.getInstance().onFrame(fId, safeData, fDlc, nowMs, hasDbcDef);

        // 差异分析统计（独立于过滤，全帧计入）
        differentialAnalyzer.onFrame(fId, safeData, fDlc);

        // 显示层过滤：实时列表/合并模式/J1939重组/位图弹窗只处理通过过滤的帧
        if (!passesFilter) return;

        // 合并模式：将更新 post 到 UI 线程，保证 mergedItems 只在 UI 线程访问
        if (mergeModeEnabled) {
            final String finalDataStr = dataStr;
            uiScheduler.post(() -> upsertMergedItem(fId, fExt, "RX",
                    curCount, intervalUs, nowMs, fDlc, safeData, finalDataStr, channel));
        }

        // 写入非合并模式环形缓冲
        liveSink.accept(entity);

        // J1939 处理（勾选J1939时对RX扩展帧生效）：地址表记录 + 本机网络管理 + TP 重组
        if (showJ1939 && fExt && safeData.length > 0) {
            J1939Decoder.Info jInfo = J1939Decoder.decode(fId);
            // Address Claimed（PGN 0xEE00）：自动记录 SA → NAME 地址表，并做本机冲突处理
            if (jInfo.pgn == 0xEE00 && fDlc >= 8) {
                J1939Decoder.AddressClaimedInfo claim =
                        J1939Decoder.decodeAddressClaimed(safeData, fDlc);
                if (claim != null) {
                    J1939Decoder.AddressClaimTable.getInstance().put(jInfo.sa, claim.name, nowMs);
                    // 地址冲突（SA 与本机相同且 NAME 不同）：对端 NAME 更小（优先级高）时
                    // 本机自动换 128~247 段空闲地址并重新声明
                    List<CANFrame> newClaim = AddressManager.getInstance()
                            .handleClaim(jInfo.sa, claim.name, nowMs);
                    if (newClaim != null) {
                        frameSender.send(newClaim, j1939Random.nextInt(
                                AddressManager.RESPONSE_DELAY_MAX_MS));
                    }
                }
            } else if (jInfo.pgn == 0xEA00 && fDlc >= 3) {
                // Request（PGN 0xEA00）：请求 Address Claimed 且目标为本机/全网 →
                // 随机 0~150ms 延时后广播本机声明（J1939-21）
                int reqPgn = (safeData[0] & 0xFF) | (safeData[1] & 0xFF) << 8 | (safeData[2] & 0xFF) << 16;
                List<CANFrame> claimResp = AddressManager.getInstance()
                        .handleRequest(jInfo.pduSpecific, reqPgn);
                if (claimResp != null) {
                    frameSender.send(claimResp, j1939Random.nextInt(
                            AddressManager.RESPONSE_DELAY_MAX_MS));
                }
            }
            // DM1/DM2：喂入故障码监控（活跃 + 历史）
            if (jInfo.pgn == 0xFECA) {
                dm1Monitor.feed(fId, safeData, fDlc, nowMs);
            } else if (jInfo.pgn == 0xFECB) {
                dm2History.feed(fId, safeData, fDlc, nowMs);
            }
            J1939Decoder.Completed tpDone = tpAssembler.feed(fId, safeData, fDlc, nowMs);
            // TP.CM 流控（CTS/EOM/Abort）同时驱动发送侧状态机（SendActivity RTS 会话）
            if (jInfo.pgn == J1939Encoder.PGN_TP_CM) {
                List<CANFrame> senderOut = TPSender.getInstance().feed(fId, safeData, fDlc, nowMs);
                if (senderOut != null && !senderOut.isEmpty()) {
                    frameSender.send(senderOut, 0);
                }
            }
            // RTS 会话自动应答（CTS/EOM）：切到单调度线程串行写出
            List<CANFrame> tpResp = tpAssembler.drainResponses();
            if (!tpResp.isEmpty()) {
                final List<CANFrame> frames = tpResp;
                TimerManager.getInstance().executeOnScheduler(() -> {
                    IPCANDevice dev = PCANDeviceHolder.getInstance().getDevice();
                    if (dev == null || !dev.isOpened()) return;
                    for (CANFrame f : frames) dev.write(f);
                });
            }
            if (tpDone != null) {
                LogRecordEntity tpEntity = new LogRecordEntity();
                tpEntity.tempId = tempIdGenerator.incrementAndGet();
                // 展示用合成ID：P=6, DP/PF/PS 取重组后的 PGN
                tpEntity.frameId = (6 << 26) | ((tpDone.pgn & 0x10000) << 8)
                        | ((tpDone.pgn & 0xFF00) << 8) | (tpDone.pgn & 0xFF) << 8 | tpDone.sa;
                tpEntity.isExtended = true;
                tpEntity.isRtr = false;
                tpEntity.dlc = tpDone.data.length;
                tpEntity.data = tpDone.data;
                tpEntity.dataStr = tpDone.data.length <= 64
                        ? bytesToHexString(tpDone.data)
                        : bytesToHexString(java.util.Arrays.copyOf(tpDone.data, 64)) + "...";
                tpEntity.timestamp = nowMs;
                tpEntity.type = "RX";
                tpEntity.count = 1;
                tpEntity.interval = 0;
                tpEntity.isStale = false;
                tpEntity.isMerged = mergeModeEnabled;
                tpEntity.createdAt = nowMs;
                if (mergeModeEnabled) {
                    final LogRecordEntity f = tpEntity;
                    uiScheduler.post(() -> upsertMergedItem(f.frameId, true, "RX",
                            1, 0, nowMs, f.dlc, f.data, f.dataStr, f.channel));
                } else {
                    liveSink.accept(tpEntity);
                }
            }
        }

        // 位图弹窗实时刷新（UI操作，必须post到主线程）；弹窗未打开时直接跳过，避免高帧率下消息洪泛
        if (bitmapHook.isActive()) {
            uiScheduler.post(() -> bitmapHook.refresh(fId, "RX", safeData, fDlc));
        }
    }

    // ---------------- 数据库插入缓冲 ----------------

    /**
     * 将记录加入插入缓冲，等下一次 flush 时批量写入
     * 缓冲达到上限时立即触发 flush，防止内存溢出
     */
    public void enqueueInsert(LogRecordEntity entity) {
        synchronized (insertBufferLock) {
            insertBuffer.add(entity);
            if (insertBuffer.size() >= INSERT_BUFFER_MAX_SIZE) {
                final List<LogRecordEntity> batch = new ArrayList<>(insertBuffer);
                insertBuffer.clear();
                dbExecutor.execute(() -> {
                    try {
                        dbWriter.insertAll(batch);
                    } catch (Exception e) {
                        Log.e(TAG, "enqueueInsert flush error", e);
                    }
                });
            }
        }
    }

    /**
     * 将缓冲中的记录批量写入数据库（uiRefresh 周期驱动）
     */
    public void flushInsertBuffer() {
        final List<LogRecordEntity> batch;
        synchronized (insertBufferLock) {
            if (insertBuffer.isEmpty()) return;
            batch = new ArrayList<>(insertBuffer);
            insertBuffer.clear();
        }
        dbExecutor.execute(() -> {
            try {
                dbWriter.insertAll(batch);
            } catch (Exception e) {
                Log.e(TAG, "flushInsertBuffer error", e);
            }
        });
    }

    /** 清空插入缓冲（清空日志时，避免旧数据稍后又写入） */
    public void clearInsertBuffer() {
        synchronized (insertBufferLock) {
            insertBuffer.clear();
        }
    }

    // ---------------- 合并模式聚合 ----------------

    /**
     * 合并模式：新增或更新聚合条目（仅在 UI 线程调用）
     * 新帧立即刷新整个列表；已有帧加入节流队列，按 MERGED_REFRESH_INTERVAL_MS 批量刷新
     */
    public void upsertMergedItem(int frameId, boolean isExtended, String type,
                                 int count, long intervalUs, long nowMs,
                                 int dlc, byte[] data, String dataStr, int channel) {
        String mergedKey = MergedItem.makeKey(frameId, isExtended, type, channel);
        MergedItem merged = mergedItems.get(mergedKey);
        boolean isNewItem = (merged == null);
        if (merged == null) {
            merged = new MergedItem();
            merged.frameId = frameId;
            merged.isExtended = isExtended;
            merged.type = type;
            merged.channel = channel;
            merged.count = 0;
        }
        merged.count = count;
        merged.interval = intervalUs;
        merged.timestamp = nowMs;
        merged.dlc = dlc;
        merged.data = data;
        merged.dataStr = dataStr != null ? dataStr : bytesToHexString(data != null ? data : new byte[0]);
        merged.isStale = false;
        mergedItems.put(mergedKey, merged);

        if (isNewItem) {
            mergedPublisher.publish(new ArrayList<>(mergedItems.values()));
        } else {
            pendingMergedUpdates.add(mergedKey);
            if (!mergedRefreshScheduled) {
                mergedRefreshScheduled = true;
                uiScheduler.postDelayed(mergedRefreshRunnable, MERGED_REFRESH_INTERVAL_MS);
            }
        }
    }

    /** 清空合并模式内存数据（切模式/清空日志时调用） */
    public void clearMerged() {
        pendingMergedUpdates.clear();
        mergedRefreshScheduled = false;
        mergedItems.clear();
        mergedPublisher.publish(new ArrayList<>());
    }

    /** 合并模式内存数据是否为空 */
    public boolean isMergedEmpty() {
        return mergedItems.isEmpty();
    }

    /**
     * 更新合并条目 stale 标记（超过 1 秒无更新的报文置灰）。
     * @return 是否有标记变化（调用方决定是否 notify）
     */
    public boolean refreshStaleFlags(long nowMs) {
        boolean anyChanged = false;
        for (MergedItem item : mergedItems.values()) {
            boolean shouldStale = (nowMs - item.timestamp) > 1000;
            if (shouldStale != item.isStale) {
                item.isStale = shouldStale;
                anyChanged = true;
            }
        }
        return anyChanged;
    }

    // ---------------- 工具 ----------------

    private static final char[] HEX_CHARS = "0123456789ABCDEF".toCharArray();

    /** 字节数组 → 空格分隔大写 hex（TX 路径也复用） */
    public static String bytesToHexString(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return "";
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (int i = 0; i < bytes.length; i++) {
            if (i > 0) sb.append(' ');
            int v = bytes[i] & 0xFF;
            sb.append(HEX_CHARS[v >>> 4]).append(HEX_CHARS[v & 0x0F]);
        }
        return sb.toString();
    }
}
