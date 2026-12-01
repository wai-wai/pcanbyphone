package com.smalleryuan.pcan.device;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.smalleryuan.pcan.database.PCANDatabase;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.repository.LogRecordRepository;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import com.smalleryuan.pcan.data.DBHelper;
import com.smalleryuan.pcan.data.FrameConfig;
import com.smalleryuan.pcan.device.IPCANDevice;
import com.smalleryuan.pcan.device.PCANUSB;
import com.smalleryuan.pcan.device.CANFrame;
import com.smalleryuan.pcan.device.PCANDeviceHolder;
import com.smalleryuan.pcan.device.TimerManager;

public class TimerManager {
    private static final String TAG = "TimerManager";
    private static final TimerManager INSTANCE = new TimerManager();

    public static TimerManager getInstance() {
        return INSTANCE;
    }

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final Map<Integer, ScheduledFuture<?>> tasks = new ConcurrentHashMap<>();
    private final Map<Integer, FrameConfig> configs = new ConcurrentHashMap<>();
    private final AtomicBoolean globalPaused = new AtomicBoolean(false);
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private PCANDatabase pcanDatabase;
    private LogRecordRepository logRecordRepository;
    private SendListener listener;
    private SendListener secondaryListener;

    public interface SendListener {
        void onFrameSent(int slotIndex, boolean success);
    }

    /** 外部发送通知（如 J1939 面板），用于让监控页统计/显示非 8 通道槽位的 TX 帧 */
    public interface ExternalTxListener {
        void onExternalTx(int canId, boolean isExtended, byte[] data);
    }

    private volatile ExternalTxListener externalTxListener;

    /**
     * 初始化 TimerManager。使用 Room PCANDatabase。
     */
    public void init(PCANDatabase database) {
        this.pcanDatabase = database;
        this.logRecordRepository = new LogRecordRepository(database.logRecordDao());
    }

    /**
     * 兼容旧签名的 init(device, helper)：忽略 device 和 helper 参数。
     */
    public void init(IPCANDevice device, DBHelper helper) {
        // 参数被忽略
    }

    public void setListener(SendListener listener) {
        this.listener = listener;
    }

    public void setSecondaryListener(SendListener listener) {
        this.secondaryListener = listener;
    }

    public void setExternalTxListener(ExternalTxListener listener) {
        this.externalTxListener = listener;
    }

    /** 外部发送成功后由发送方调用（数据为完整载荷，可为 null） */
    public void notifyExternalTx(int canId, boolean isExtended, byte[] data) {
        ExternalTxListener l = externalTxListener;
        if (l != null) {
            try {
                l.onExternalTx(canId, isExtended, data);
            } catch (Exception e) {
                Log.e(TAG, "notifyExternalTx error", e);
            }
        }
    }

    /** 在单调度线程上执行（PCANUSB.write 非线程安全，所有发送必须串行） */
    public void executeOnScheduler(Runnable r) {
        scheduler.execute(r);
    }

    /** 在单调度线程延迟执行（毫秒），用于 J1939 协议响应的随机延时（如 Address Claim 应答） */
    public void executeOnSchedulerDelayed(Runnable r, long delayMs) {
        scheduler.schedule(r, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
    }

    public void updateConfig(int slotIndex, FrameConfig config) {
        configs.put(slotIndex, config);
    }

    public FrameConfig getConfig(int slotIndex) {
        return configs.get(slotIndex);
    }

    public void startSlot(int slotIndex) {
        stopSlot(slotIndex);
        FrameConfig config = configs.get(slotIndex);
        if (config == null) return;

        int interval = Math.max(config.intervalMs, 50);
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
            if (globalPaused.get()) return;
            sendOnce(slotIndex);
        }, 0, interval, TimeUnit.MILLISECONDS);
        tasks.put(slotIndex, future);
        Log.d(TAG, "startSlot " + slotIndex + " interval=" + interval);
    }

    public void stopSlot(int slotIndex) {
        ScheduledFuture<?> future = tasks.remove(slotIndex);
        if (future != null) {
            future.cancel(false);
        }
        Log.d(TAG, "stopSlot " + slotIndex);
    }

    public void sendOnce(int slotIndex) {
        FrameConfig config = configs.get(slotIndex);
        if (config == null) return;

        try {
            CANFrame frame = new CANFrame(config.frameId, config.isExtended, config.data);
            boolean success = false;
            // 动态从 PCANDeviceHolder 获取当前 pcan 实例，
            // 避免 init 时缓存的旧引用在设备关闭/重新打开后失效的问题
            IPCANDevice currentDevice = PCANDeviceHolder.getInstance().getDevice();
            if (currentDevice != null && currentDevice.isOpened()) {
                currentDevice.write(frame);
                success = true;
            }
            if (logRecordRepository != null) {
                LogRecordEntity entity = new LogRecordEntity();
                entity.frameId = config.frameId;
                entity.isExtended = config.isExtended;
                entity.isRtr = false;
                entity.dlc = Math.min(config.data.length, 8);
                entity.data = config.data;
                entity.dataStr = bytesToHexString(config.data);
                entity.timestamp = System.currentTimeMillis();
                entity.type = "TX";
                entity.count = 1;
                entity.interval = 0;
                entity.isStale = false;
                entity.createdAt = System.currentTimeMillis();
                logRecordRepository.insert(entity);
            }
            if (listener != null) {
                final boolean s = success;
                uiHandler.post(() -> listener.onFrameSent(slotIndex, s));
            }
            if (secondaryListener != null) {
                secondaryListener.onFrameSent(slotIndex, success);
            }
        } catch (Exception e) {
            Log.e(TAG, "sendOnce error", e);
        }
    }

    public boolean isRunning(int slotIndex) {
        ScheduledFuture<?> future = tasks.get(slotIndex);
        return future != null && !future.isCancelled();
    }

    public void setGlobalPaused(boolean paused) {
        globalPaused.set(paused);
    }

    public boolean isGlobalPaused() {
        return globalPaused.get();
    }

    public void stopAll() {
        for (ScheduledFuture<?> future : tasks.values()) {
            future.cancel(false);
        }
        tasks.clear();
    }

    public void shutdown() {
        stopAll();
        scheduler.shutdownNow();
    }

    private static final char[] HEX_CHARS = "0123456789ABCDEF".toCharArray();

    private String bytesToHexString(byte[] bytes) {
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
