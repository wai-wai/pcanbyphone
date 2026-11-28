package com.smalleryuan.pcan;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.util.Log;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.smalleryuan.pcan.adapter.MergedAdapter;
import com.smalleryuan.pcan.database.PCANDatabase;
import com.smalleryuan.pcan.entity.LogRecordEntity;
import com.smalleryuan.pcan.entity.MergedItem;
import com.smalleryuan.pcan.repository.FilterConfigRepository;
import com.smalleryuan.pcan.repository.LogRecordRepository;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends AppCompatActivity {

    private static final String TAG = "PCAN-Main";

    // 数据更新监听接口（用于BitMapDialog实时刷新）
    public interface DataUpdateListener {
        void onDialogClosed();
    }

    private Button btnDebug;
    private Button btnFunction;
    private View debugPage;
    private View functionPage;
    private View filterPanel;
    private long lastBackTime = 0;
    private static final long EXIT_INTERVAL = 2000;

    private Button btnPcanPower;
    private Spinner spinnerBaudrate;
    // 与 PCAN Basic API 的 PCAN_BAUD_* 常量严格对齐（顺序从高频到低频）
    private String[] baudrates = {"1M", "800K", "500K", "250K", "125K", "100K", "95K", "83K", "50K", "47K", "33K", "20K", "10K", "5K"};
    private int[] baudrateValues = {1000000, 800000, 500000, 250000, 125000, 100000, 95238, 83333, 50000, 47619, 33333, 20000, 10000, 5000};
    private boolean isPcanOpened = false;

    private View txIndicator;
    private View rxIndicator;
    private TextView tvRxCount;
    private TextView tvTxCount;
    private boolean txActive = false;
    private boolean rxActive = false;
    private volatile long lastTxTimeMs = 0;
    private volatile long lastRxTimeMs = 0;
    private TextView tvFilterStatus;
    private Button btnPause;

    private EditText etFilterIds;
    private CheckBox cbMergeFrames;
    private CheckBox cbShowTx;

    private Button sendBtn;

    private androidx.recyclerview.widget.RecyclerView logRecycler;
    private com.smalleryuan.pcan.adapter.LiveListAdapter liveListAdapter;
    private com.smalleryuan.pcan.adapter.MergedAdapter mergedAdapter;
    private androidx.lifecycle.MutableLiveData<java.util.List<com.smalleryuan.pcan.entity.MergedItem>> mergedLiveData;
    private volatile boolean mergeModeEnabled = false;
    private volatile boolean showTxEnabled = true;

    // 非合并模式环形缓冲（线程安全，新数据在尾部）
    private final com.smalleryuan.pcan.util.RingBuffer<LogRecordEntity> liveBuffer =
            new com.smalleryuan.pcan.util.RingBuffer<>(500);
    // 记录上次列表大小，用于判断是否自动滚动
    private boolean autoScrollToBottom = true;
    // 临时 ID 生成器：数据库自增 id 写入前都是 0，用这个保证 DiffUtil 能区分不同项
    private final AtomicInteger tempIdGenerator = new AtomicInteger(0);

    // 合并模式下的内存聚合数据（key: frameId_isExtended_type）
    // ⚠️ 只允许在 UI 线程访问，保证线程安全和插入顺序
    private final java.util.Map<String, com.smalleryuan.pcan.entity.MergedItem> mergedItems = new java.util.LinkedHashMap<>();
    private volatile long sessionStartTime = 0;
    private TextView tvHeaderTime;
    private TextView tvHeaderInterval;
    private TextView tvHeaderCount;
    // 间隔和计数用 ConcurrentHashMap，后台线程可安全访问
    private final java.util.Map<String, Long> lastFrameNanos = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> firstFrameUs = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Integer> frameCounts = new java.util.concurrent.ConcurrentHashMap<>();

    // 数据库插入缓冲：批量插入，减少 PagingSource 失效频率，避免 UI 卡死
    private final java.util.List<LogRecordEntity> insertBuffer = new java.util.ArrayList<>();
    private final Object insertBufferLock = new Object();
    private static final long INSERT_FLUSH_INTERVAL_MS = 500; // 每 500ms 批量插入一次，平衡实时性和性能
    private static final int INSERT_BUFFER_MAX_SIZE = 500; // 缓冲上限，超过立即 flush，防止内存溢出
    private final Runnable flushRunnable = new Runnable() {
        @Override
        public void run() {
            flushInsertBuffer();
            uiHandler.postDelayed(this, INSERT_FLUSH_INTERVAL_MS);
        }
    };

    // 旧数据自动清理：只保留最近 1 小时的日志，防止数据库无限增长导致卡顿
    private static final long LOG_RETENTION_MS = 60 * 60 * 1000L; // 1小时
    private static final long CLEANUP_INTERVAL_MS = 5 * 60 * 1000L; // 每5分钟清理一次
    private static final long STALE_KEY_THRESHOLD_MS = 10 * 60 * 1000L; // 10分钟未更新的key视为过期
    private final Runnable cleanupRunnable = new Runnable() {
        @Override
        public void run() {
            long cutoff = System.currentTimeMillis() - LOG_RETENTION_MS;
            dbExecutor.execute(() -> {
                try {
                    int deleted = pcanDatabase.logRecordDao().deleteOldRecords(cutoff);
                    if (deleted > 0) {
                        Log.i(TAG, "Cleaned up " + deleted + " old log records");
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Cleanup error", e);
                }
            });

            // 清理过期的时间戳和计数缓存，防止内存无限增长
            long staleCutoff = System.currentTimeMillis() - STALE_KEY_THRESHOLD_MS;
            java.util.Iterator<java.util.Map.Entry<String, Long>> iter =
                    lastFrameNanos.entrySet().iterator();
            int cleanedCount = 0;
            while (iter.hasNext()) {
                java.util.Map.Entry<String, Long> entry = iter.next();
                if (entry.getValue() < staleCutoff) {
                    iter.remove();
                    frameCounts.remove(entry.getKey());
                    firstFrameUs.remove(entry.getKey());
                    cleanedCount++;
                }
            }
            if (cleanedCount > 0) {
                Log.i(TAG, "Cleaned up " + cleanedCount + " stale keys from frameCounts/lastFrameNanos");
            }

            uiHandler.postDelayed(this, CLEANUP_INTERVAL_MS);
        }
    };

    // 合并模式 UI 刷新节流：避免高帧率下每帧都刷新导致 UI 卡死
    private final Set<String> pendingMergedUpdates = new java.util.HashSet<>();
    private boolean mergedRefreshScheduled = false;
    private static final long MERGED_REFRESH_INTERVAL_MS = 100; // 合并模式下最高 10fps 刷新
    private final Runnable mergedRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            mergedRefreshScheduled = false;
            if (!mergeModeEnabled || pendingMergedUpdates.isEmpty()) return;
            Set<String> updates = new java.util.HashSet<>(pendingMergedUpdates);
            pendingMergedUpdates.clear();
            for (String key : updates) {
                String[] parts = key.split("_", 3);
                if (parts.length < 3) continue;
                try {
                    int frameId = Integer.parseInt(parts[0]);
                    boolean isExtended = "EXT".equals(parts[1]);
                    String type = parts[2];
                    mergedAdapter.updateItem(frameId, isExtended, type);
                } catch (NumberFormatException ignored) {}
            }
        }
    };

    // 统一的 UI 刷新任务：200ms 刷新一次，整合列表、计数、指示器状态
    private static final long UI_REFRESH_INTERVAL_MS = 200;
    private static final long INDICATOR_TIMEOUT_MS = 500;
    private final Runnable uiRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPaused.get()) {
                refreshLiveList();
            }
            updateCounters();
            updateIndicators();
            uiHandler.postDelayed(this, UI_REFRESH_INTERVAL_MS);
        }
    };

    private void updateCounters() {
        if (tvRxCount != null) tvRxCount.setText(String.valueOf(rxCount.get()));
        if (tvTxCount != null) tvTxCount.setText(String.valueOf(txCount.get()));
    }

    private void updateIndicators() {
        long now = System.currentTimeMillis();

        // TX指示器：500ms内有TX则亮
        boolean txOn = (now - lastTxTimeMs) < INDICATOR_TIMEOUT_MS;
        if (txOn != txActive) {
            txActive = txOn;
            if (txIndicator != null) {
                txIndicator.setBackgroundResource(txOn ? R.drawable.tx_indicator_on : R.drawable.tx_indicator_off);
            }
        }

        // RX指示器：500ms内有RX则亮
        boolean rxOn = (now - lastRxTimeMs) < INDICATOR_TIMEOUT_MS;
        if (rxOn != rxActive) {
            rxActive = rxOn;
            if (rxIndicator != null) {
                rxIndicator.setBackgroundResource(rxOn ? R.drawable.tx_indicator_on : R.drawable.tx_indicator_off);
            }
        }
    }

    // 上次刷新时的缓冲版本号与 TX 过滤状态：无变化时跳过整轮刷新
    private long lastLiveVersion = -1;
    private boolean lastLiveShowTx = true;

    /**
     * 刷新非合并模式列表（取环形缓冲快照 + TX 过滤 + 滚动控制）
     */
    private void refreshLiveList() {
        if (mergeModeEnabled) return;
        long ver = liveBuffer.version();
        if (ver == lastLiveVersion && showTxEnabled == lastLiveShowTx) return;
        lastLiveVersion = ver;
        lastLiveShowTx = showTxEnabled;

        java.util.List<LogRecordEntity> snapshot = liveBuffer.snapshot();

        // TX 过滤
        if (!showTxEnabled) {
            java.util.List<LogRecordEntity> filtered = new java.util.ArrayList<>();
            for (LogRecordEntity entity : snapshot) {
                if ("RX".equals(entity.type)) {
                    filtered.add(entity);
                }
            }
            snapshot = filtered;
        }

        final java.util.List<LogRecordEntity> finalList = snapshot;

        // 计算刷新前是否在底部
        androidx.recyclerview.widget.LinearLayoutManager layoutManager =
                (androidx.recyclerview.widget.LinearLayoutManager) logRecycler.getLayoutManager();
        boolean wasAtBottom = true;
        if (layoutManager != null) {
            int lastVisible = layoutManager.findLastCompletelyVisibleItemPosition();
            int itemCount = liveListAdapter.getItemCount();
            wasAtBottom = (itemCount == 0) || (lastVisible >= itemCount - 1);
        }

        liveListAdapter.submitList(finalList);

        // 如果之前在底部，刷新后继续滚到底部
        if (autoScrollToBottom && wasAtBottom && !finalList.isEmpty()) {
            logRecycler.scrollToPosition(finalList.size() - 1);
        }
    }

    private IPCANDevice pcan;
    private PCANDatabase pcanDatabase;
    private LogRecordRepository logRecordRepository;
    private FilterConfigRepository filterConfigRepository;
    private DBHelper dbHelper;
    // 使用单线程 executor：避免 open/close/write 并发竞态（USB 连接非线程安全）
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    // 数据库操作专用 executor：与 PCAN 操作分离，避免阻塞（仅用于写入）
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor();
    // 查询/导出专用线程池：和写入分离，避免预览/导出时阻塞插入
    private final ExecutorService queryExecutor = Executors.newSingleThreadExecutor();
    
    // 设备状态相关
    private View vDeviceStatus;
    private TextView tvDeviceStatus;
    private boolean deviceConnected = false;
    private android.hardware.usb.UsbDevice detectedDevice = null;
    // 设备扫描定时器
    private final java.util.Timer deviceScanTimer = new java.util.Timer();
    private static final long DEVICE_SCAN_INTERVAL_MS = 2000;
    private final AtomicBoolean polling = new AtomicBoolean(false);
    private final AtomicBoolean isPaused = new AtomicBoolean(false);
    private final AtomicBoolean isPollingRunning = new AtomicBoolean(false);
    private final AtomicInteger frameCount = new AtomicInteger(0);
    private final AtomicInteger rxCount = new AtomicInteger(0);
    private final AtomicInteger txCount = new AtomicInteger(0);
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private volatile boolean isClosing = false;
    private volatile boolean isOpening = false; // 防重入：快速点击 "打开" 按钮时跳过
    private Thread pollingThread; // polling 独立线程，不走 executor（避免 close 任务被阻塞）

    // 失联检测阈值: 1秒内无更新则视为失联 (在 polling 线程内每约 1 秒执行一次)
    private static final long STALE_THRESHOLD_NS = 1_000_000_000L;

    // 位图弹窗（用于实时刷新）
    private BitMapDialog bitMapDialog;
    // RX 线程可读的弹窗活跃标志：弹窗关闭时跳过每帧 post，避免高帧率下消息洪泛
    private volatile boolean bitmapDialogActive = false;
    private int trackingFrameId = -1; // 当前跟踪显示的帧ID
    private String trackingFrameType = ""; // "RX" or "TX"

    private final Set<Integer> filterIds = ConcurrentHashMap.newKeySet();

    // 设备通过 PCANDeviceHolder.setSelectedDevice() 在启动前注入，
    // MainActivity.onCreate() 会自动读取并打开，无需通过此方法传递。
    public static void start(Activity from) {
        Intent intent = new Intent(from, MainActivity.class);
        from.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main_new);

        // 从全局单例 holder 取设备（不再自行 new PCANUSB，避免多实例导致 USB 文件描述符泄漏）
        PCANDeviceHolder.getInstance().init(getApplicationContext());
        pcan = PCANDeviceHolder.getInstance().getOrCreateDevice();
        
        pcanDatabase = PCANDatabase.getInstance(this);
        logRecordRepository = new LogRecordRepository(pcanDatabase.logRecordDao());
        filterConfigRepository = new FilterConfigRepository(pcanDatabase.filterConfigDao());
        dbHelper = new DBHelper(this);

        // 初始化定时任务管理器（TimerManager 内部会动态从 holder 取 pcan 实例，无需传入）
        TimerManager.getInstance().init(pcanDatabase);
        TimerManager.getInstance().setGlobalPaused(false);

        initSidebar();
        initDebugPage();
        initFunctionPage();

        if (getIntent().getBooleanExtra("open_function", false)) {
            showFunctionPage();
        } else {
            showDebugPage();
        }

        // 注意：不再在此处调用 getWritableDatabase() 触发数据库初始化
        // SQLiteOpenHelper 会在首次需要时自动创建/升级数据库
        // 在主线程调用 getWritableDatabase() 可能导致 JNI critical lock 警告

        // 在后台线程加载过滤器配置，避免主线程阻塞
        executor.execute(() -> {
            Set<Integer> savedFilterIds = filterConfigRepository.getFilterIds();
            boolean savedMergeEnabled = filterConfigRepository.isMergeEnabled();
            uiHandler.post(() -> {
                filterIds.clear();
                filterIds.addAll(savedFilterIds);

                StringBuilder idsStr = new StringBuilder();
                for (int id : filterIds) {
                    if (idsStr.length() > 0) idsStr.append(", ");
                    idsStr.append(String.format("%03X", id));
                }
                etFilterIds.setText(idsStr.toString());
                mergeModeEnabled = savedMergeEnabled;
                cbMergeFrames.setChecked(savedMergeEnabled);
                tvFilterStatus.setText(filterIds.isEmpty() ? "过滤: 全部" : "过滤: " + filterIds.size() + "个ID");
            });
        });

        // 如果 holder 中已经有选中的设备（例如从 DeviceSelectorActivity 跳转而来），
        // 则自动使用该设备 + 选中的波特率打开一次，避免用户再次手动点击 "打开"
        UsbDevice preSelected = PCANDeviceHolder.getInstance().getSelectedDevice();
        if (preSelected != null && pcan != null && !pcan.isOpened()) {
            // 自动打开
            int savedBaud = PCANDeviceHolder.getInstance().getSelectedBaudrate();
            // 将 spinner 定位到与 savedBaud 最接近的选项
            for (int i = 0; i < baudrateValues.length; i++) {
                if (baudrateValues[i] == savedBaud) {
                    spinnerBaudrate.setSelection(i);
                    break;
                }
            }
            openPcanInternal(preSelected, savedBaud);
        } else if (pcan != null && pcan.isOpened()) {
            startPolling();
            isPcanOpened = true;
            updatePcanButton();
        }
        
        // 启动设备扫描定时器
        startDeviceScan();
    }

    private void startDeviceScan() {
        deviceScanTimer.scheduleAtFixedRate(new java.util.TimerTask() {
            @Override
            public void run() {
                // 添加 pcan null 检查，避免 NPE 导致整个 Timer 静默死亡
                if (pcan == null) return;
                java.util.List<android.hardware.usb.UsbDevice> devices;
                try {
                    devices = pcan.listDevices();
                } catch (Exception e) {
                    Log.w(TAG, "listDevices error", e);
                    return;
                }
                boolean hasDevice = !devices.isEmpty();
                android.hardware.usb.UsbDevice newDevice = hasDevice ? devices.get(0) : null;

                if (hasDevice != deviceConnected || (newDevice != null && !newDevice.equals(detectedDevice))) {
                    deviceConnected = hasDevice;
                    detectedDevice = newDevice;

                    uiHandler.post(() -> updateDeviceStatus());
                }
            }
        }, 0, DEVICE_SCAN_INTERVAL_MS);
    }
    
    private void updateDeviceStatus() {
        if (vDeviceStatus == null || tvDeviceStatus == null) return;
        
        if (deviceConnected && detectedDevice != null) {
            vDeviceStatus.setBackgroundResource(R.drawable.device_status_connected);
            tvDeviceStatus.setText("已连接");
            tvDeviceStatus.setTextColor(getColor(R.color.green));
            btnPcanPower.setEnabled(true);
        } else {
            vDeviceStatus.setBackgroundResource(R.drawable.device_status_disconnected);
            tvDeviceStatus.setText("未连接");
            tvDeviceStatus.setTextColor(getColor(R.color.gray));
            btnPcanPower.setEnabled(false);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // 处理从 SendActivity 返回时的页面跳转请求
        // FLAG_ACTIVITY_CLEAR_TOP|SINGLE_TOP 会触发 onNewIntent 而非 onCreate
        if (intent != null && intent.getBooleanExtra("open_function", false)) {
            showFunctionPage();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // stale 检测已移至 polling 线程内（约每 1 秒执行一次），无需在 UI 线程单独调度
        // 仅在设备暂停时不检测（isPaused 在 polling 线程中生效）
    }

    @Override
    protected void onPause() {
        super.onPause();
        // stale 检测随 polling 线程停止而停止，无需额外清理
    }

    private final Runnable staleCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (!mergeModeEnabled || mergedItems.isEmpty()) {
                uiHandler.postDelayed(this, 2000);
                return;
            }
            long nowMs = System.currentTimeMillis();
            boolean anyChanged = false;
            for (MergedItem item : mergedItems.values()) {
                boolean shouldStale = (nowMs - item.timestamp) > 1000;
                if (shouldStale != item.isStale) {
                    item.isStale = shouldStale;
                    anyChanged = true;
                }
            }
            if (anyChanged) {
                mergedAdapter.notifyItemRangeChanged(0, mergedAdapter.getItemCount(), "stale");
            }
            uiHandler.postDelayed(this, 2000);
        }
    };

    private void initSidebar() {
        btnDebug = findViewById(R.id.btn_monitor);
        btnFunction = findViewById(R.id.btn_function);
        sendBtn = findViewById(R.id.btn_send_fab);

        btnDebug.setOnClickListener(v -> showDebugPage());
        btnFunction.setOnClickListener(v -> showFunctionPage());
        sendBtn.setOnClickListener(v -> SendActivity.start(this));
    }

    private void initDebugPage() {
        debugPage = findViewById(R.id.page_debug);
        functionPage = findViewById(R.id.page_function);
        filterPanel = findViewById(R.id.filter_panel);

        tvFilterStatus = findViewById(R.id.tv_filter_status);
        btnPause = findViewById(R.id.btn_pause);
        btnPcanPower = findViewById(R.id.btn_pcan_power);
        spinnerBaudrate = findViewById(R.id.spinner_baudrate);
        txIndicator = findViewById(R.id.tx_indicator);
        rxIndicator = findViewById(R.id.rx_indicator);
        tvRxCount = findViewById(R.id.tv_rx_count);
        tvTxCount = findViewById(R.id.tv_tx_count);
        
        // 设备状态视图
        vDeviceStatus = findViewById(R.id.v_device_status);
        tvDeviceStatus = findViewById(R.id.tv_device_status);

        etFilterIds = findViewById(R.id.et_filter_ids);
        cbMergeFrames = findViewById(R.id.cb_merge_frames);
        cbShowTx = findViewById(R.id.cb_show_tx);
        showTxEnabled = cbShowTx.isChecked();

        ArrayAdapter<String> baudAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, baudrates);
        baudAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerBaudrate.setAdapter(baudAdapter);
        spinnerBaudrate.setSelection(2); // 500K

        btnPcanPower.setOnClickListener(v -> togglePcanPower());

        logRecycler = findViewById(R.id.log_recycler);
        liveListAdapter = new com.smalleryuan.pcan.adapter.LiveListAdapter(this);
        mergedAdapter = new MergedAdapter(this);

        // 合并模式数据源初始化
        mergedLiveData = new androidx.lifecycle.MutableLiveData<>(new java.util.ArrayList<>());
        mergedLiveData.observe(this, items -> {
            mergedAdapter.submitList(items);
        });

        logRecycler.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(this));
        logRecycler.setAdapter(liveListAdapter); // 初始使用非合并模式 Adapter

        // 滚动监听：用户往上滚就取消自动滚动到底部
        logRecycler.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull androidx.recyclerview.widget.RecyclerView recyclerView, int dx, int dy) {
                super.onScrolled(recyclerView, dx, dy);
                if (dy < 0) {
                    // 向上滚动（看历史数据），取消自动滚动
                    autoScrollToBottom = false;
                } else if (dy > 0) {
                    // 向下滚动，检查是否滚到底了
                    androidx.recyclerview.widget.LinearLayoutManager lm =
                            (androidx.recyclerview.widget.LinearLayoutManager) logRecycler.getLayoutManager();
                    if (lm != null) {
                        int lastVisible = lm.findLastCompletelyVisibleItemPosition();
                        int itemCount = logRecycler.getAdapter().getItemCount();
                        if (lastVisible >= itemCount - 1) {
                            autoScrollToBottom = true;
                        }
                    }
                }
            }
        });

        // 启动批量插入 flush 定时任务（每 500ms 写入一次，减少 UI 刷新频率）
        uiHandler.postDelayed(flushRunnable, INSERT_FLUSH_INTERVAL_MS);
        // 启动旧数据清理任务
        uiHandler.postDelayed(cleanupRunnable, CLEANUP_INTERVAL_MS);
        // 启动 UI 刷新任务
        uiHandler.postDelayed(uiRefreshRunnable, UI_REFRESH_INTERVAL_MS);

        // RecyclerView 性能优化
        logRecycler.setHasFixedSize(true);          // 固定尺寸，避免每次插入重新测量
        logRecycler.setItemViewCacheSize(20);       // 增加缓存，减少绑定次数
        logRecycler.setDrawingCacheEnabled(true);
        logRecycler.setDrawingCacheQuality(android.view.View.DRAWING_CACHE_QUALITY_LOW);

        // 表头引用，用于合并模式切换
        tvHeaderTime = findViewById(R.id.tv_header_time);
        tvHeaderInterval = findViewById(R.id.tv_header_interval);
        tvHeaderCount = findViewById(R.id.tv_header_count);

        if (pcan != null && pcan.isOpened()) {
            isPcanOpened = true;
            updatePcanButton();
        }

        // 点击日志项弹出位图显示
        liveListAdapter.setOnItemClickListener((item, position) -> {
            showBitMapDialog(item);
        });
        mergedAdapter.setOnItemClickListener((item, position) -> {
            showBitMapDialog(item);
        });

        findViewById(R.id.btn_clear_log).setOnClickListener(v -> {
            sessionStartTime = System.currentTimeMillis(); // 清空后重置会话开始时间
            frameCounts.clear(); // 清空计数
            lastFrameNanos.clear(); // 清空间隔时间
            firstFrameUs.clear(); // 清空首帧时间
            pendingMergedUpdates.clear();
            mergedRefreshScheduled = false;
            uiHandler.removeCallbacks(mergedRefreshRunnable);
            // 先清空插入缓冲，避免旧数据稍后又写入
            synchronized (insertBufferLock) {
                insertBuffer.clear();
            }
            dbExecutor.execute(() -> {
                logRecordRepository.deleteAll();
            });
            frameCount.set(0);
            rxCount.set(0);
            txCount.set(0);
            if (tvRxCount != null) tvRxCount.setText("0");
            if (tvTxCount != null) tvTxCount.setText("0");
            lastFrameNanos.clear();
            firstFrameUs.clear();
            frameCounts.clear();
            // 清空非合并模式环形缓冲
            liveBuffer.clear();
            // 清空合并模式的内存数据
            mergedItems.clear();
            if (mergeModeEnabled) {
                mergedLiveData.setValue(new java.util.ArrayList<>());
            } else {
                liveListAdapter.submitList(new java.util.ArrayList<>());
            }
            autoScrollToBottom = true;
        });

        findViewById(R.id.btn_apply_filter).setOnClickListener(v -> applyFilter());
        findViewById(R.id.btn_clear_filter).setOnClickListener(v -> clearFilter());

        cbMergeFrames.setOnCheckedChangeListener((buttonView, isChecked) -> {
            mergeModeEnabled = isChecked;
            if (isChecked) {
                // 切换到合并模式
                logRecycler.setAdapter(mergedAdapter);
                mergedAdapter.setMergeMode(true);
                mergedItems.clear();
                mergedLiveData.setValue(new java.util.ArrayList<>());
            } else {
                // 切换到非合并模式
                logRecycler.setAdapter(liveListAdapter);
                autoScrollToBottom = true;
                refreshLiveList();
            }
            executor.execute(() -> {
                filterConfigRepository.setMergeEnabled(isChecked);
            });
        });

        cbShowTx.setOnCheckedChangeListener((buttonView, isChecked) -> {
            showTxEnabled = isChecked;
            // 非合并模式下立即刷新一次列表
            if (!mergeModeEnabled) {
                refreshLiveList();
            }
        });

        btnPause.setOnClickListener(v -> togglePause());

        TimerManager.getInstance().setSecondaryListener((slotIndex, success) -> {
            try {
                // 后台线程执行（TimerManager scheduler 线程）
                // 仅做数据计算和存储，UI更新统一由 uiRefreshRunnable 每200ms处理
                frameCount.incrementAndGet();
                txCount.incrementAndGet();
                lastTxTimeMs = System.currentTimeMillis();

                if (!showTxEnabled) return;
                FrameConfig config = TimerManager.getInstance().getConfig(slotIndex);
                if (config == null) return;
                byte[] configData = config.data;
                int dataLen = configData != null ? configData.length : 0;
                long nowMs = System.currentTimeMillis();
                long nowUs = nowMs * 1000L;

                byte[] dataCopy = null;
                if (configData != null && dataLen > 0) {
                    dataCopy = new byte[dataLen];
                    System.arraycopy(configData, 0, dataCopy, 0, dataLen);
                }

                final byte[] finalDataCopy = dataCopy;
                final int finalDataLen = dataLen;
                final int finalFrameId = config.frameId;
                final boolean finalIsExtended = config.isExtended;

                String tsKey = finalFrameId + "_" + (finalIsExtended ? "EXT" : "STD") + "_TX_TIMER";

                // 计算间隔（微秒）（ConcurrentHashMap，线程安全）
                Long lastUs = lastFrameNanos.get(tsKey);
                long intervalUs = (lastUs != null) ? (nowUs - lastUs) : 0L;
                lastFrameNanos.put(tsKey, nowUs);

                // 计数（ConcurrentHashMap，线程安全）
                Integer curCount = frameCounts.get(tsKey);
                if (curCount == null) curCount = 0;
                curCount = curCount + 1;
                frameCounts.put(tsKey, curCount);

                // 合并模式：将更新 post 到 UI 线程，保证 mergedItems 只在 UI 线程访问
                if (mergeModeEnabled && showTxEnabled) {
                    final int finalCurCount = curCount;
                    final long finalIntervalUs = intervalUs;
                    final byte[] finalData = finalDataCopy != null ? finalDataCopy : new byte[0];
                    uiHandler.post(() -> upsertMergedItem(finalFrameId, finalIsExtended, "TX",
                            finalCurCount, finalIntervalUs, nowMs,
                            Math.min(finalDataLen, 8), finalData, null));
                }

                LogRecordEntity entity = new LogRecordEntity();
                entity.tempId = tempIdGenerator.incrementAndGet();
                entity.frameId = finalFrameId;
                entity.isExtended = finalIsExtended;
                entity.isRtr = false;
                entity.dlc = Math.min(finalDataLen, 8);
                entity.data = finalDataCopy != null ? finalDataCopy : new byte[0];
                entity.dataStr = bytesToHexString(entity.data);
                entity.timestamp = nowMs;
                entity.type = "TX";
                entity.count = curCount;
                entity.interval = intervalUs;
                entity.isStale = false;
                entity.isMerged = mergeModeEnabled;
                entity.createdAt = nowMs;

                // TX帧已在TimerManager.sendOnce()中写入数据库，此处不再重复写入
                // 只有用户选择显示TX时，才写入环形缓冲供非合并模式显示
                if (showTxEnabled) {
                    liveBuffer.add(entity);
                }

                // 位图弹窗实时刷新（UI操作，必须post到主线程）
                uiHandler.post(() -> {
                    refreshBitMapDialogIfNeeded(finalFrameId, "TX", finalDataCopy, finalDataLen);
                });
            } catch (Exception e) {
                Log.e(TAG, "secondaryListener error", e);
            }
        });
    }

    private void initFunctionPage() {
        functionPage = findViewById(R.id.page_function);

        // 日志管理展开/收起
        Button btnLogManager = findViewById(R.id.btn_log_manager);
        View logManagerContent = findViewById(R.id.log_manager_content);
        btnLogManager.setOnClickListener(v -> {
            if (logManagerContent.getVisibility() == View.VISIBLE) {
                logManagerContent.setVisibility(View.GONE);
                btnLogManager.setText("日志管理");
            } else {
                logManagerContent.setVisibility(View.VISIBLE);
                btnLogManager.setText("收起");
            }
        });

        // 初始化导出日期时间默认值
        EditText etStartDate = findViewById(R.id.et_export_start_date);
        EditText etStartTime = findViewById(R.id.et_export_start_time);
        EditText etEndDate = findViewById(R.id.et_export_end_date);
        EditText etEndTime = findViewById(R.id.et_export_end_time);

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm");
        Date now = new Date();
        etStartDate.setText(dateFormat.format(now));
        etStartTime.setText("00:00");
        etEndDate.setText(dateFormat.format(now));
        etEndTime.setText(timeFormat.format(now));

        // 日期选择点击事件
        etStartDate.setOnClickListener(v -> showDatePicker(etStartDate));
        etEndDate.setOnClickListener(v -> showDatePicker(etEndDate));

        // 导出日志按钮
        findViewById(R.id.btn_export_logs).setOnClickListener(v -> exportLogsWithDateRange());

        // 预览日志按钮
        findViewById(R.id.btn_preview_logs).setOnClickListener(v -> showLogPreviewDialog());

        // 清理全部日志按钮
        findViewById(R.id.btn_clear_all_logs).setOnClickListener(v -> showClearLogsDialog());
    }

    private void showDatePicker(EditText editText) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        try {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd");
            java.util.Date date = sdf.parse(editText.getText().toString());
            if (date != null) cal.setTime(date);
        } catch (Exception e) {}
        new android.app.DatePickerDialog(this, (view, year, month, dayOfMonth) -> {
            editText.setText(String.format("%04d-%02d-%02d", year, month + 1, dayOfMonth));
        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).show();
    }

    private android.app.ProgressDialog exportProgressDialog;

    /** 显示水平进度条导出对话框（UI 线程调用） */
    private void showExportProgress(long total) {
        dismissExportProgress();
        android.app.ProgressDialog dlg = new android.app.ProgressDialog(this);
        dlg.setTitle("导出日志");
        dlg.setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL);
        dlg.setMax((int) Math.max(total, 1));
        dlg.setMessage("正在导出...");
        dlg.setCancelable(false);
        dlg.show();
        exportProgressDialog = dlg;
    }

    private void updateExportProgress(int done, int total) {
        android.app.ProgressDialog dlg = exportProgressDialog;
        if (dlg == null) return;
        int max = (int) Math.max(total, 1);
        if (dlg.getMax() != max) dlg.setMax(max);
        dlg.setProgress(done);
        dlg.setMessage("正在导出 " + (total > 0 ? done * 100 / total : 0) + "% (" + done + "/" + total + ")");
    }

    private void dismissExportProgress() {
        if (exportProgressDialog != null) {
            try { exportProgressDialog.dismiss(); } catch (Exception ignored) {}
            exportProgressDialog = null;
        }
    }

    private void exportLogsWithDateRange() {
        EditText etStartDate = findViewById(R.id.et_export_start_date);
        EditText etStartTime = findViewById(R.id.et_export_start_time);
        EditText etEndDate = findViewById(R.id.et_export_end_date);
        EditText etEndTime = findViewById(R.id.et_export_end_time);

        String startDate = etStartDate.getText().toString().trim();
        String startTime = etStartTime.getText().toString().trim();
        String endDate = etEndDate.getText().toString().trim();
        String endTime = etEndTime.getText().toString().trim();

        if (startDate.isEmpty() || endDate.isEmpty()) {
            Toast.makeText(this, "请选择日期", Toast.LENGTH_SHORT).show();
            return;
        }

        // 补全秒数
        if (startTime.length() == 5) startTime += ":00";
        if (endTime.length() == 5) endTime += ":00";

        final String finalStartDate = startDate;
        final String finalStartTime = startTime;
        final String finalEndDate = endDate;
        final String finalEndTime = endTime;

        queryExecutor.submit(() -> {
            long startMs = dbHelper.parseDateTime(finalStartDate, finalStartTime);
            long endMs = dbHelper.parseDateTime(finalEndDate, finalEndTime);

            if (startMs == 0 || endMs == 0) {
                uiHandler.post(() -> Toast.makeText(this, "日期时间格式错误", Toast.LENGTH_SHORT).show());
                return;
            }

            File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            String fileName = "pcan_log_" + startDate + "_to_" + endDate + ".csv";
            File outputFile = new File(downloadDir, fileName);

            long total = dbHelper.getLogsCount(startMs, endMs);
            if (total <= 0) {
                uiHandler.post(() -> Toast.makeText(this, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                return;
            }
            uiHandler.post(() -> showExportProgress(total));
            boolean success = dbHelper.exportLogsToText(outputFile, startMs, endMs, (done, t) ->
                    uiHandler.post(() -> updateExportProgress(done, t)));
            uiHandler.post(() -> {
                dismissExportProgress();
                if (success) {
                    com.google.android.material.snackbar.Snackbar.make(functionPage,
                            "日志已导出: " + fileName, com.google.android.material.snackbar.Snackbar.LENGTH_LONG)
                            .setAction("查看", vv -> {
                                android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                                try { startActivity(intent); } catch (Exception e) {
                                    Toast.makeText(this, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                }
                            }).show();
                } else {
                    Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void showClearLogsDialog() {
        new AlertDialog.Builder(this)
                .setTitle("清理全部日志")
                .setMessage("确定要清理全部日志吗？此操作不可恢复！")
                .setPositiveButton("确定", (dialog, which) -> {
                    dbExecutor.execute(() -> {
                        dbHelper.clearAllLogs();
                        uiHandler.post(() -> Toast.makeText(this, "日志已清理", Toast.LENGTH_SHORT).show());
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void togglePcanPower() {
        if (isOpening) {
            Toast.makeText(this, "设备正在打开，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isClosing) {
            Toast.makeText(this, "设备正在关闭，请稍候", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isPcanOpened) {
            closePcan();
        } else {
            int baudIdx = spinnerBaudrate.getSelectedItemPosition();
            int baudrate = baudrateValues[baudIdx];
            // 优先级：1. holder中选中的设备 2. 自动检测到的设备
            UsbDevice selected = PCANDeviceHolder.getInstance().getSelectedDevice();
            if (selected == null) {
                selected = detectedDevice;
            }
            if (selected == null) {
                Toast.makeText(this, "未检测到设备", Toast.LENGTH_SHORT).show();
                return;
            }
            // 保存选中的设备到holder，便于后续使用
            PCANDeviceHolder.getInstance().setSelectedDevice(selected);
            PCANDeviceHolder.getInstance().setSelectedBaudrate(baudrate);
            openPcanInternal(selected, baudrate);
        }
    }

    /**
     * 统一的打开流程。
     * @param preferDevice 优先使用的 USB 设备（可能为 null，此时自动扫描列表第一台）
     * @param baudrateHz   目标 CAN 波特率（Hz）
     */
    private void openPcanInternal(final UsbDevice preferDevice, final int baudrateHz) {
        if (isOpening || isClosing) return;
        isOpening = true;

        executor.submit(() -> {
            try {
                // 复用 holder 中的 PCANUSB 实例（不 new），保证 USB 资源全局唯一
                IPCANDevice device = PCANDeviceHolder.getInstance().getOrCreateDevice();
                if (device == null) {
                    uiHandler.post(() -> Toast.makeText(MainActivity.this,
                            "无法创建PCAN实例", Toast.LENGTH_SHORT).show());
                    return;
                }

                // 若设备已打开，先关闭以重置状态（CAN 芯片切换波特率需要重新 init）
                if (device.isOpened()) {
                    try { device.close(); } catch (Exception ignored) {}
                }

                // 选择 USB 设备
                UsbDevice usbDevice = preferDevice;
                if (usbDevice == null) {
                    List<UsbDevice> devices = device.listDevices();
                    if (devices != null && !devices.isEmpty()) {
                        usbDevice = devices.get(0);
                    }
                }

                if (usbDevice == null) {
                    uiHandler.post(() -> Toast.makeText(MainActivity.this,
                            "未找到USB设备", Toast.LENGTH_SHORT).show());
                    return;
                }

                // 请求权限（若无权限则阻塞等待用户点击授权）
                if (!device.hasPermission(usbDevice)) {
                    boolean granted = device.requestPermission(usbDevice);
                    if (!granted) {
                        uiHandler.post(() -> Toast.makeText(MainActivity.this,
                                "USB 权限被拒绝", Toast.LENGTH_SHORT).show());
                        return;
                    }
                }

                int btr0btr1 = calculateBTR0BTR1(baudrateHz);
                int result = device.open(usbDevice, btr0btr1);
                if (result != 0) {
                    // 失败路径：关闭释放资源
                    try { device.close(); } catch (Exception ignored) {}
                    uiHandler.post(() -> Toast.makeText(MainActivity.this,
                            "打开失败: " + result, Toast.LENGTH_SHORT).show());
                    return;
                }

                // 成功：更新 holder、成员、TimerManager，启动 polling
                PCANDeviceHolder.getInstance().setDevice(device);
                PCANDeviceHolder.getInstance().setSelectedDevice(usbDevice);
                PCANDeviceHolder.getInstance().setSelectedBaudrate(baudrateHz);
                pcan = device;
                isPcanOpened = true;

                uiHandler.post(() -> {
                    updatePcanButton();
                    Toast.makeText(MainActivity.this, "已打开", Toast.LENGTH_SHORT).show();
                    startPolling();
                });
            } catch (Exception e) {
                Log.e(TAG, "openPcan error", e);
                // 失败路径：清理 holder 中 device 的 opened 状态
                try {
                    IPCANDevice d = PCANDeviceHolder.getInstance().getDevice();
                    if (d != null) d.close();
                } catch (Exception ignored) {}
                uiHandler.post(() -> Toast.makeText(MainActivity.this,
                        "打开失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            } finally {
                isOpening = false;
            }
        });
    }

    /**
     * 根据目标 CAN 波特率（Hz）返回 PCAN Basic API 的波特率常量。
     * 数值直接来自官方头文件 PCAN_BAUD_* 定义：低 8 位 = BTR0，高 8 位 = BTR1，
     * 由 PCANUSB.canInit() 拆成两个字节后通过 CMD_BITRATE 命令下发到 USB 设备。
     *
     * 常量对照：
     *   PCAN_BAUD_1M   = 0x0014
     *   PCAN_BAUD_800K = 0x0016
     *   PCAN_BAUD_500K = 0x001C
     *   PCAN_BAUD_250K = 0x011C
     *   PCAN_BAUD_125K = 0x031C
     *   PCAN_BAUD_100K = 0x432F
     *   PCAN_BAUD_95K  = 0xC34E  (95,238 kBit/s)
     *   PCAN_BAUD_83K  = 0x852B  (83,333 kBit/s)
     *   PCAN_BAUD_50K  = 0x472F
     *   PCAN_BAUD_47K  = 0x1414  (47,619 kBit/s)
     *   PCAN_BAUD_33K  = 0x8B2F  (33,333 kBit/s)
     *   PCAN_BAUD_20K  = 0x532F
     *   PCAN_BAUD_10K  = 0x672F
     *   PCAN_BAUD_5K   = 0x7F7F
     */
    private int calculateBTR0BTR1(int baudrate) {
        switch (baudrate) {
            case 1000000: return 0x0014;
            case 800000:  return 0x0016;
            case 500000:  return 0x001C;
            case 250000:  return 0x011C;
            case 125000:  return 0x031C;
            case 100000:  return 0x432F;
            case 95238:   return 0xC34E;
            case 83333:   return 0x852B;
            case 50000:   return 0x472F;
            case 47619:   return 0x1414;
            case 33333:   return 0x8B2F;
            case 20000:   return 0x532F;
            case 10000:   return 0x672F;
            case 5000:    return 0x7F7F;
            default:      return 0x001C; // 500K 默认
        }
    }

    private void closePcan() {
        if (isClosing) return;
        isClosing = true;
        isPaused.set(false);
        TimerManager.getInstance().stopAll();
        // 先停止 polling（独立线程，可被 join 打断）
        stopPolling();

        executor.submit(() -> {
            try {
                // 通过 holder 统一关闭，保证单例状态一致
                PCANDeviceHolder.getInstance().closeDevice();
            } catch (Exception e) {
                Log.e(TAG, "closePcan error", e);
            }
            pcan = PCANDeviceHolder.getInstance().getDevice(); // 可能仍持有实例，但已关闭
            uiHandler.post(() -> {
                isPcanOpened = false;
                isClosing = false;
                updatePcanButton();
                Toast.makeText(this, "已关闭", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void updatePcanButton() {
        if (btnPcanPower == null) return;
        if (isPcanOpened) {
            btnPcanPower.setText("关闭");
            btnPcanPower.setBackgroundResource(R.drawable.bg_btn_red);
            spinnerBaudrate.setEnabled(false);
        } else {
            btnPcanPower.setText("打开");
            btnPcanPower.setBackgroundResource(R.drawable.bg_btn_green);
            spinnerBaudrate.setEnabled(true);
        }
    }

    private void showDebugPage() {
        debugPage.setVisibility(View.VISIBLE);
        functionPage.setVisibility(View.GONE);
        filterPanel.setVisibility(View.VISIBLE);
        btnDebug.setTextColor(getColor(R.color.white));
        btnFunction.setTextColor(getColor(R.color.light_gray));
        if (sendBtn != null) {
            sendBtn.setTextColor(getColor(R.color.light_gray));
        }
    }

    private void showFunctionPage() {
        debugPage.setVisibility(View.GONE);
        functionPage.setVisibility(View.VISIBLE);
        filterPanel.setVisibility(View.GONE);
        btnDebug.setTextColor(getColor(R.color.light_gray));
        btnFunction.setTextColor(getColor(R.color.white));
        if (sendBtn != null) {
            sendBtn.setTextColor(getColor(R.color.light_gray));
        }
    }

    private void applyFilter() {
        String filterText = etFilterIds.getText().toString().trim();
        filterIds.clear();

        if (!filterText.isEmpty()) {
            String[] parts = filterText.split("[,，\\s]+");
            for (String part : parts) {
                part = part.trim();
                if (!part.isEmpty()) {
                    try {
                        int id = Integer.parseInt(part, 16);
                        filterIds.add(id);
                    } catch (NumberFormatException e) {
                        Toast.makeText(this, "无效ID: " + part, Toast.LENGTH_SHORT).show();
                    }
                }
            }
        }

        tvFilterStatus.setText(filterIds.isEmpty() ? "过滤: 全部" : "过滤: " + filterIds.size() + "个ID");
        Toast.makeText(this, filterIds.isEmpty() ? "已取消过滤" : "已应用 " + filterIds.size() + " 个ID过滤", Toast.LENGTH_SHORT).show();

        saveFilterConfig();
    }

    private void clearFilter() {
        filterIds.clear();
        etFilterIds.setText("");
        tvFilterStatus.setText("过滤: 全部");
        Toast.makeText(this, "已清除过滤", Toast.LENGTH_SHORT).show();
        saveFilterConfig();
    }

    private void saveFilterConfig() {
        final Set<Integer> ids = ConcurrentHashMap.newKeySet();
        ids.addAll(filterIds);
        final boolean mergeEnabled = cbMergeFrames.isChecked();
        dbExecutor.execute(() -> {
            filterConfigRepository.setFilterIds(ids);
            filterConfigRepository.setMergeEnabled(mergeEnabled);
        });
    }

    private boolean matchesFilter(int id) {
        return filterIds.isEmpty() || filterIds.contains(id);
    }

    private void togglePause() {
        boolean paused = isPaused.getAndSet(!isPaused.get());
        if (paused) {
            btnPause.setText("暂停");
            btnPause.setBackgroundResource(R.drawable.bg_btn_orange);
        } else {
            btnPause.setText("继续");
            btnPause.setBackgroundResource(R.drawable.bg_btn_blue_selector);
        }
    }

    private void startPolling() {
        stopPolling(); // 确保旧线程已停止
        sessionStartTime = System.currentTimeMillis(); // 记录本次会话开始时间
        polling.set(true);
        pollingThread = new Thread(() -> {
            pollLoop();
        }, "PCAN-Poll");
        pollingThread.setDaemon(true);
        pollingThread.start();
        uiHandler.postDelayed(staleCheckRunnable, 2000);
        // 清空之前的数据，重新开始
        frameCounts.clear();
        lastFrameNanos.clear();
            firstFrameUs.clear();
        mergedItems.clear();
        liveBuffer.clear();
        tempIdGenerator.set(0);
        uiHandler.post(() -> {
            if (mergeModeEnabled) {
                mergedLiveData.setValue(new java.util.ArrayList<>());
            } else {
                liveListAdapter.submitList(new java.util.ArrayList<>());
            }
        });
    }

    /**
     * 安全停止 polling 线程：设置停止标志 + 中断 + 最多等待1秒
     */
    private void stopPolling() {
        polling.set(false);
        uiHandler.removeCallbacks(staleCheckRunnable);
        Thread thread = pollingThread;
        if (thread == null) return;
        pollingThread = null;
        thread.interrupt();
        try {
            thread.join(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final int RX_POLL_TIMEOUT_MS = 5;  // 5ms 超时，提升响应速度
    private static final int MAX_READS_PER_LOOP = 100; // 每轮最多读取次数，防止死循环
    private void pollLoop() {
        Log.i(TAG, "pollLoop started, isOpened=" + (pcan != null && pcan.isOpened()));
        long pollCount = 0;
        long frameCountSnapshot = 0;
        long lastLogTime = System.currentTimeMillis();
        while (polling.get()) {
            try {
                if (pcan == null || !pcan.isOpened()) {
                    uiHandler.post(() -> Toast.makeText(MainActivity.this, "设备已断开", Toast.LENGTH_SHORT).show());
                    break;
                }

                int readsThisRound = 0;
                // 持续读取直到无数据，快速排空 USB 缓冲区和 rxQueue
                while (readsThisRound < MAX_READS_PER_LOOP) {
                    CANFrame frame = new CANFrame();
                    int status = pcan.read(frame, RX_POLL_TIMEOUT_MS);
                    pollCount++;

                    if (status == 0) {
                        // ✅ 收到了有效帧
                        readsThisRound++;
                        if (pollCount % 1000 == 1) {
                            Log.i(TAG, ">>> pollLoop: GOT FRAME id=0x" + Integer.toHexString(frame.id)
                                    + " ext=" + frame.isExtended + " dlc=" + frame.dlc);
                        }
                        boolean passesFilter = matchesFilter(frame.id);
                        if (passesFilter) {
                            frameCount.incrementAndGet();
                            rxCount.incrementAndGet();
                            lastRxTimeMs = System.currentTimeMillis();

                            // 日志写入不暂停，通过 processReceivedFrame 统一处理
                            final int fId = frame.id;
                            final boolean fExt = frame.isExtended;
                            final int fDlc = frame.dlc;
                            final byte[] fData;
                            if (frame.data != null && frame.dlc > 0) {
                                fData = new byte[frame.dlc];
                                System.arraycopy(frame.data, 0, fData, 0, frame.dlc);
                            } else {
                                fData = null;
                            }
                            processReceivedFrame(fId, fExt, fDlc, fData, frame.timestampUs);
                        }
                    } else {
                        // 没收到帧，退出内层循环，等待下一轮
                        break;
                    }
                }

                // 无数据时每5秒打印一次状态
                if (readsThisRound == 0) {
                    long now = System.currentTimeMillis();
                    if (now - lastLogTime > 5000) {
                        Log.i(TAG, "pollLoop running: " + pollCount + " reads, no frame yet");
                        lastLogTime = now;
                    }
                } else if (pollCount - frameCountSnapshot >= 1000) {
                    // 每处理1000帧打印一次进度
                    frameCountSnapshot = pollCount;
                    Log.i(TAG, "pollLoop progress: " + pollCount + " reads, " + frameCount.get() + " frames matched");
                }
            } catch (Exception e) {
                Log.e(TAG, "pollLoop error", e);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        Log.i(TAG, "pollLoop ended, total received=" + frameCount.get());
    }

    private void processReceivedFrame(int fId, boolean fExt, int fDlc, byte[] fData, long timestampUs) {
        long nowMs = System.currentTimeMillis();
        String tsKey = fId + "_" + (fExt ? "EXT" : "STD") + "_RX";

        lastFrameNanos.put(tsKey, timestampUs);

        // 间隔显示用全程平均周期：(最新帧时间 - 首帧时间) / (次数-1)。
        // XCAN 固件的时间戳是 USB 打包时刻而非总线接收时刻，且帧以 burst 方式批量发送，
        // 单帧间隔和滑动平均都会严重失真；全程平均对打包节奏免疫，与 PCAN 参考软件
        // 的"周期"列语义一致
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
        entity.createdAt = nowMs;

        // 合并模式：将更新 post 到 UI 线程，保证 mergedItems 只在 UI 线程访问
        if (mergeModeEnabled) {
            final String finalDataStr = dataStr;
            uiHandler.post(() -> upsertMergedItem(fId, fExt, "RX",
                    curCount, intervalUs, nowMs, fDlc, safeData, finalDataStr));
        }

        enqueueInsert(entity);
        // 写入非合并模式环形缓冲
        liveBuffer.add(entity);

        // 位图弹窗实时刷新（UI操作，必须post到主线程）；弹窗未打开时直接跳过，避免高帧率下消息洪泛
        if (bitmapDialogActive) {
            uiHandler.post(() -> refreshBitMapDialogIfNeeded(fId, "RX", safeData, fDlc));
        }
    }

    /**
     * 合并模式：新增或更新聚合条目（仅在 UI 线程调用）
     * 新帧立即刷新整个列表；已有帧加入节流队列，按 MERGED_REFRESH_INTERVAL_MS 批量刷新
     */
    private void upsertMergedItem(int frameId, boolean isExtended, String type,
                                  int count, long intervalUs, long nowMs,
                                  int dlc, byte[] data, String dataStr) {
        String mergedKey = MergedItem.makeKey(frameId, isExtended, type);
        MergedItem merged = mergedItems.get(mergedKey);
        boolean isNewItem = (merged == null);
        if (merged == null) {
            merged = new MergedItem();
            merged.frameId = frameId;
            merged.isExtended = isExtended;
            merged.type = type;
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
            mergedLiveData.setValue(new java.util.ArrayList<>(mergedItems.values()));
        } else {
            pendingMergedUpdates.add(mergedKey);
            if (!mergedRefreshScheduled) {
                mergedRefreshScheduled = true;
                uiHandler.postDelayed(mergedRefreshRunnable, MERGED_REFRESH_INTERVAL_MS);
            }
        }
    }

    /**
     * 显示位图弹窗（Room + Paging版本）
     */
    private void showBitMapDialog(LogRecordEntity entity) {
        if (bitMapDialog != null && bitMapDialog.isShowing()) {
            bitMapDialog.dismiss();
        }

        trackingFrameId = entity.frameId;
        trackingFrameType = entity.type;

        bitMapDialog = new BitMapDialog(this);
        bitMapDialog.setFrameData(entity);
        bitMapDialog.setDataUpdateListener(() -> {
            trackingFrameId = -1;
            trackingFrameType = "";
            bitmapDialogActive = false;
            bitMapDialog = null;
        });
        bitMapDialog.setOnDismissListener(d -> bitmapDialogActive = false);
        bitMapDialog.show();
        bitmapDialogActive = true;
    }

    /**
     * 显示位图弹窗（合并模式 MergedItem 版本）
     */
    private void showBitMapDialog(MergedItem item) {
        if (bitMapDialog != null && bitMapDialog.isShowing()) {
            bitMapDialog.dismiss();
        }

        trackingFrameId = item.frameId;
        trackingFrameType = item.type;

        LogRecordEntity entity = new LogRecordEntity();
        entity.frameId = item.frameId;
        entity.isExtended = item.isExtended;
        entity.isRtr = false;
        entity.dlc = item.dlc;
        entity.data = item.data != null ? item.data : new byte[0];
        entity.dataStr = item.dataStr;
        entity.timestamp = item.timestamp;
        entity.type = item.type;

        bitMapDialog = new BitMapDialog(this);
        bitMapDialog.setFrameData(entity);
        bitMapDialog.setDataUpdateListener(() -> {
            trackingFrameId = -1;
            trackingFrameType = "";
            bitmapDialogActive = false;
            bitMapDialog = null;
        });
        bitMapDialog.setOnDismissListener(d -> bitmapDialogActive = false);
        bitMapDialog.show();
        bitmapDialogActive = true;
    }

    /**
     * 将记录加入插入缓冲，等下一次 flush 时批量写入
     * 缓冲达到上限时立即触发 flush，防止内存溢出
     */
    private void enqueueInsert(LogRecordEntity entity) {
        synchronized (insertBufferLock) {
            insertBuffer.add(entity);
            if (insertBuffer.size() >= INSERT_BUFFER_MAX_SIZE) {
                final java.util.List<LogRecordEntity> batch = new java.util.ArrayList<>(insertBuffer);
                insertBuffer.clear();
                dbExecutor.execute(() -> {
                    try {
                        logRecordRepository.insertAll(batch);
                    } catch (Exception e) {
                        Log.e(TAG, "enqueueInsert flush error", e);
                    }
                });
                return;
            }
        }
    }

    /**
     * 将缓冲中的记录批量写入数据库
     */
    private void flushInsertBuffer() {
        final java.util.List<LogRecordEntity> batch;
        synchronized (insertBufferLock) {
            if (insertBuffer.isEmpty()) return;
            batch = new java.util.ArrayList<>(insertBuffer);
            insertBuffer.clear();
        }
        dbExecutor.execute(() -> {
            try {
                logRecordRepository.insertAll(batch);
            } catch (Exception e) {
                Log.e(TAG, "flushInsertBuffer error", e);
            }
        });
    }

    /**
     * 实时刷新位图弹窗（如果有打开）
     */
    private void refreshBitMapDialogIfNeeded(int frameId, String type, byte[] data, int dlc) {
        if (bitMapDialog != null && bitMapDialog.isShowing()
                && frameId == trackingFrameId && type.equals(trackingFrameType)) {
            bitMapDialog.refreshData(data, dlc);
        }
    }

    private void exportLogs() {
        showExportDialog();
    }

    private void showExportDialog() {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_export, null);
        
        EditText etStartDate = dialogView.findViewById(R.id.et_start_date);
        EditText etStartTime = dialogView.findViewById(R.id.et_start_time);
        EditText etEndDate = dialogView.findViewById(R.id.et_end_date);
        EditText etEndTime = dialogView.findViewById(R.id.et_end_time);
        CheckBox cbExportAll = dialogView.findViewById(R.id.cb_export_all);

        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd");
        SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss");
        Date now = new Date();
        
        etStartDate.setText(dateFormat.format(now));
        etStartTime.setText("00:00:00");
        etEndDate.setText(dateFormat.format(now));
        etEndTime.setText(timeFormat.format(now));

        cbExportAll.setOnCheckedChangeListener((buttonView, isChecked) -> {
            etStartDate.setEnabled(!isChecked);
            etStartTime.setEnabled(!isChecked);
            etEndDate.setEnabled(!isChecked);
            etEndTime.setEnabled(!isChecked);
        });

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("导出日志")
                .setView(dialogView)
                .setPositiveButton("导出", (dialog, which) -> {
                    queryExecutor.submit(() -> {
                        long startTime, endTime;
                        if (cbExportAll.isChecked()) {
                            startTime = 0;
                            endTime = Long.MAX_VALUE;
                        } else {
                            startTime = dbHelper.parseDateTime(etStartDate.getText().toString(), etStartTime.getText().toString());
                            endTime = dbHelper.parseDateTime(etEndDate.getText().toString(), etEndTime.getText().toString());
                        }

                        if (!cbExportAll.isChecked() && (startTime == 0 || endTime == 0)) {
                            uiHandler.post(() -> Toast.makeText(MainActivity.this, "请输入有效的日期时间", Toast.LENGTH_SHORT).show());
                            return;
                        }

                        File downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        String fileName = "pcan_log_" + System.currentTimeMillis() + ".csv";
                        File outputFile = new File(downloadDir, fileName);

                        long total = dbHelper.getLogsCount(startTime, endTime);
                        if (total <= 0) {
                            uiHandler.post(() -> Toast.makeText(MainActivity.this, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                            return;
                        }
                        uiHandler.post(() -> showExportProgress(total));
                        boolean success = dbHelper.exportLogsToText(outputFile, startTime, endTime, (done, t) ->
                                uiHandler.post(() -> updateExportProgress(done, t)));
                        uiHandler.post(() -> {
                            dismissExportProgress();
                            if (success) {
                                // 使用 Snackbar 替代 Toast
                                com.google.android.material.snackbar.Snackbar.make(
                                        dialogView,
                                        "日志已导出到: " + outputFile.getName(),
                                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                                ).setAction("查看", vv -> {
                                    // 打开文件管理器
                                    android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                    intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                                    try {
                                        startActivity(intent);
                                    } catch (Exception e) {
                                        // 如果没有能打开 CSV 的应用，尝试打开下载目录
                                        android.content.Intent dirIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                        dirIntent.setDataAndType(android.net.Uri.fromFile(downloadDir), "resource/folder");
                                        try {
                                            startActivity(dirIntent);
                                        } catch (Exception e2) {
                                            Toast.makeText(MainActivity.this, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                        }
                                    }
                                }).show();
                            } else {
                                Toast.makeText(MainActivity.this, "导出失败", Toast.LENGTH_SHORT).show();
                            }
                        });
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showLogPreviewDialog() {
        android.app.AlertDialog.Builder builder = new android.app.AlertDialog.Builder(this);
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_preview, null);
        builder.setTitle("日志预览")
                .setView(dialogView)
                .setPositiveButton("关闭", null);

        android.app.AlertDialog dialog = builder.create();
        dialog.show();

        // 获取视图组件
        android.widget.Button btnSelectDate = dialogView.findViewById(R.id.btn_select_date);
        android.widget.TextView tvSelectedDate = dialogView.findViewById(R.id.tv_selected_date);
        android.widget.EditText etStartTime = dialogView.findViewById(R.id.et_start_time);
        android.widget.EditText etEndTime = dialogView.findViewById(R.id.et_end_time);
        android.widget.TextView tvLogCount = dialogView.findViewById(R.id.tv_log_count);
        androidx.recyclerview.widget.RecyclerView rvPreviewLogs = dialogView.findViewById(R.id.rv_preview_logs);
        android.widget.Button btnQuery = dialogView.findViewById(R.id.btn_query);
        android.widget.Button btnExportPreview = dialogView.findViewById(R.id.btn_export_preview);
        android.widget.TextView tvLoadMore = dialogView.findViewById(R.id.tv_load_more);

        // 分页相关变量
        final int PAGE_SIZE = 200;
        final long[] currentStartMs = {0};
        final long[] currentEndMs = {0};
        final int[] totalCount = {0};
        final int[] currentOffset = {0};
        final boolean[] isLoading = {false};
        final boolean[] hasMore = {true};

        // 当前选中的日期（毫秒，时间戳），默认选中今天
        final long[] selectedDateMs = {0};

        // 设置 RecyclerView
        androidx.recyclerview.widget.LinearLayoutManager layoutManager = new androidx.recyclerview.widget.LinearLayoutManager(this);
        rvPreviewLogs.setLayoutManager(layoutManager);
        LogPreviewAdapter previewAdapter = new LogPreviewAdapter();
        rvPreviewLogs.setAdapter(previewAdapter);

        // 加载日志的内部方法（首次加载）
        java.util.function.Consumer<String[]> loadLogsFirstTime = (times) -> {
            String startTime = times[0];
            String endTime = times[1];
            
            currentStartMs[0] = parseTime(selectedDateMs[0], startTime);
            currentEndMs[0] = parseTime(selectedDateMs[0], endTime);
            
            if (currentStartMs[0] == 0 || currentEndMs[0] == 0) {
                uiHandler.post(() -> tvLogCount.setText("请输入有效的时间格式 (HH:mm)"));
                return;
            }
            
            queryExecutor.execute(() -> {
                int total = (int) dbHelper.getLogsCount(currentStartMs[0], currentEndMs[0]);
                totalCount[0] = total;
                currentOffset[0] = 0;
                
                List<DBHelper.LogRecord> logs = dbHelper.getLogsPaginated(currentStartMs[0], currentEndMs[0], 0, PAGE_SIZE);
                hasMore[0] = logs.size() >= PAGE_SIZE;
                
                uiHandler.post(() -> {
                    previewAdapter.setLogs(logs);
                    tvLogCount.setText("共 " + total + " 条日志，显示 " + Math.min(logs.size(), total) + " 条");
                    tvLoadMore.setVisibility(hasMore[0] ? android.view.View.VISIBLE : android.view.View.GONE);
                    btnExportPreview.setEnabled(total > 0);
                });
            });
        };
        
        // 加载更多的内部方法
        java.util.function.Consumer<Boolean> loadMoreLogs = (isInitial) -> {
            if (isLoading[0] || !hasMore[0]) return;
            isLoading[0] = true;
            
            queryExecutor.execute(() -> {
                currentOffset[0] += PAGE_SIZE;
                List<DBHelper.LogRecord> logs = dbHelper.getLogsPaginated(currentStartMs[0], currentEndMs[0], currentOffset[0], PAGE_SIZE);
                hasMore[0] = logs.size() >= PAGE_SIZE;
                
                uiHandler.post(() -> {
                    previewAdapter.addLogs(logs);
                    tvLogCount.setText("共 " + totalCount[0] + " 条日志，显示 " + previewAdapter.getItemCount() + " 条");
                    tvLoadMore.setVisibility(hasMore[0] ? android.view.View.VISIBLE : android.view.View.GONE);
                    isLoading[0] = false;
                });
            });
        };

        // 初始化时自动加载当天的日志
        java.util.Calendar today = java.util.Calendar.getInstance();
        int initYear = today.get(java.util.Calendar.YEAR);
        int initMonth = today.get(java.util.Calendar.MONTH);
        int initDay = today.get(java.util.Calendar.DAY_OF_MONTH);

        // 设置初始日期显示
        today.set(java.util.Calendar.HOUR_OF_DAY, 0);
        today.set(java.util.Calendar.MINUTE, 0);
        today.set(java.util.Calendar.SECOND, 0);
        today.set(java.util.Calendar.MILLISECOND, 0);
        selectedDateMs[0] = today.getTimeInMillis();
        tvSelectedDate.setText(String.format("%04d-%02d-%02d", initYear, initMonth + 1, initDay));

        // 初始只查总数，不加载列表（懒加载，点击查询再加载）
        final long initStart = today.getTimeInMillis();
        final long initEnd = initStart + 24L * 60 * 60 * 1000 - 1;
        queryExecutor.execute(() -> {
            long total = dbHelper.getLogsCount(initStart, initEnd);
            uiHandler.post(() -> {
                tvLogCount.setText("共 " + total + " 条日志，点击查询查看");
                btnExportPreview.setEnabled(total > 0);
                currentStartMs[0] = initStart;
                currentEndMs[0] = initEnd;
            });
        });

        // 日期选择按钮
        btnSelectDate.setOnClickListener(v -> {
            // 显示日期选择器
            android.app.DatePickerDialog dateDialog = new android.app.DatePickerDialog(
                    this,
                    (view, year, month, dayOfMonth) -> {
                        // 设置为当天的 00:00:00
                        java.util.Calendar cal = java.util.Calendar.getInstance();
                        cal.set(year, month, dayOfMonth, 0, 0, 0);
                        cal.set(java.util.Calendar.MILLISECOND, 0);
                        selectedDateMs[0] = cal.getTimeInMillis();

                        tvSelectedDate.setText(String.format("%04d-%02d-%02d", year, month + 1, dayOfMonth));
                        
                        // 获取时间输入框的值，如果为空则使用默认值
                        String startTime = etStartTime.getText().toString().trim();
                        String endTime = etEndTime.getText().toString().trim();
                        if (startTime.isEmpty()) startTime = "00:00";
                        if (endTime.isEmpty()) endTime = "23:59";
                        
                        // 只更新总数和时间范围，不自动加载列表
                        long selStart = parseTime(selectedDateMs[0], startTime);
                        long selEnd = parseTime(selectedDateMs[0], endTime);
                        currentStartMs[0] = selStart;
                        currentEndMs[0] = selEnd;
                        if (selStart != 0 && selEnd != 0) {
                            queryExecutor.execute(() -> {
                                long total = dbHelper.getLogsCount(selStart, selEnd);
                                uiHandler.post(() -> {
                                    tvLogCount.setText("共 " + total + " 条日志，点击查询查看");
                                    btnExportPreview.setEnabled(total > 0);
                                });
                            });
                        }
                    },
                    initYear,
                    initMonth,
                    initDay
            );
            dateDialog.show();
        });

        // 查询按钮点击事件
        btnQuery.setOnClickListener(v -> {
            String startTime = etStartTime.getText().toString().trim();
            String endTime = etEndTime.getText().toString().trim();
            if (startTime.isEmpty()) startTime = "00:00";
            if (endTime.isEmpty()) endTime = "23:59";
            loadLogsFirstTime.accept(new String[]{startTime, endTime});
        });

        // 导出按钮点击事件
        btnExportPreview.setOnClickListener(v -> {
            if (currentStartMs[0] == 0 || currentEndMs[0] == 0) {
                Toast.makeText(this, "请先选择日期并查询日志", Toast.LENGTH_SHORT).show();
                return;
            }
            
            queryExecutor.execute(() -> {
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
                File downloadDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
                String fileName = "pcan_log_" + System.currentTimeMillis() + ".csv";
                File outputFile = new File(downloadDir, fileName);

                long total = dbHelper.getLogsCount(currentStartMs[0], currentEndMs[0]);
                if (total <= 0) {
                    uiHandler.post(() -> Toast.makeText(MainActivity.this, "该时间段没有日志", Toast.LENGTH_SHORT).show());
                    return;
                }
                uiHandler.post(() -> showExportProgress(total));
                boolean success = dbHelper.exportLogsToText(outputFile, currentStartMs[0], currentEndMs[0], (done, t) ->
                        uiHandler.post(() -> updateExportProgress(done, t)));

                uiHandler.post(() -> {
                    dismissExportProgress();
                    if (success) {
                        // 使用 Snackbar 替代 Toast
                        com.google.android.material.snackbar.Snackbar.make(
                                dialogView,
                                "日志已导出到: " + outputFile.getName(),
                                com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                        ).setAction("查看", vv -> {
                            // 打开文件管理器
                            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                            intent.setDataAndType(android.net.Uri.fromFile(outputFile), "text/csv");
                            try {
                                startActivity(intent);
                            } catch (Exception e) {
                                // 如果没有能打开 CSV 的应用，尝试打开下载目录
                                android.content.Intent dirIntent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                                dirIntent.setDataAndType(android.net.Uri.fromFile(downloadDir), "resource/folder");
                                try {
                                    startActivity(dirIntent);
                                } catch (Exception e2) {
                                    Toast.makeText(MainActivity.this, "文件已保存: " + outputFile.getAbsolutePath(), Toast.LENGTH_LONG).show();
                                }
                            }
                        }).show();
                    } else {
                        Toast.makeText(MainActivity.this, "导出失败", Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });

        // 设置滑动监听器，实现上滑加载更多
        rvPreviewLogs.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull androidx.recyclerview.widget.RecyclerView recyclerView, int dx, int dy) {
                super.onScrolled(recyclerView, dx, dy);
                if (dy > 0) { // 向下滚动
                    int lastVisible = layoutManager.findLastVisibleItemPosition();
                    int total = previewAdapter.getItemCount();
                    if (lastVisible >= total - 5 && hasMore[0] && !isLoading[0]) {
                        loadMoreLogs.accept(false);
                    }
                }
            }
        });
    }

    private long parseTime(long dateMs, String timeStr) {
        try {
            String[] parts = timeStr.split(":");
            if (parts.length < 2) return 0;
            int hour = Integer.parseInt(parts[0]);
            int minute = Integer.parseInt(parts[1]);
            int second = parts.length > 2 ? Integer.parseInt(parts[2]) : 0;

            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.setTimeInMillis(dateMs);
            cal.set(java.util.Calendar.HOUR_OF_DAY, hour);
            cal.set(java.util.Calendar.MINUTE, minute);
            cal.set(java.util.Calendar.SECOND, second);
            cal.set(java.util.Calendar.MILLISECOND, 0);
            return cal.getTimeInMillis();
        } catch (Exception e) {
            return 0;
        }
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

    @Override
    protected void onDestroy() {
        polling.set(false);
        isPaused.set(false);
        stopPolling();
        deviceScanTimer.cancel();
        uiHandler.removeCallbacksAndMessages(null);
        dismissExportProgress();
        executor.shutdownNow();
        dbExecutor.shutdown();
        queryExecutor.shutdown();
        TimerManager.getInstance().stopAll();
        TimerManager.getInstance().setSecondaryListener(null);
        TimerManager.getInstance().shutdown();
        PCANDeviceHolder.getInstance().clearDevice();
        pcan = null;
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (functionPage != null && functionPage.getVisibility() == View.VISIBLE) {
            showDebugPage();
        } else {
            long currentTime = System.currentTimeMillis();
            if (currentTime - lastBackTime > EXIT_INTERVAL) {
                Toast.makeText(this, "再按一次退出", Toast.LENGTH_SHORT).show();
                lastBackTime = currentTime;
            } else {
                super.onBackPressed();
            }
        }
    }
}