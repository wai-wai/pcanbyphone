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
    private CheckBox cbJ1939;
    private CheckBox cbFilterEnabled;
    private Button btnLoadDbc;
    private TextView tvDbcStatus;

    private Button sendBtn;

    private androidx.recyclerview.widget.RecyclerView logRecycler;
    private com.smalleryuan.pcan.adapter.LiveListAdapter liveListAdapter;
    private com.smalleryuan.pcan.adapter.MergedAdapter mergedAdapter;
    private androidx.lifecycle.MutableLiveData<java.util.List<com.smalleryuan.pcan.entity.MergedItem>> mergedLiveData;
    private volatile boolean mergeModeEnabled = false;
    // 过滤使能开关：false 时所有帧直接放行（规则保留在输入框和数据库中）
    private volatile boolean filterEnabled = true;
    private volatile boolean showTxEnabled = true;
    private volatile boolean showJ1939 = false;
    // J1939 BAM 多包重组器（勾选J1939时对RX扩展帧生效）
    private final com.smalleryuan.pcan.j1939.J1939Decoder.TPAssembler tpAssembler =
            new com.smalleryuan.pcan.j1939.J1939Decoder.TPAssembler();

    // J1939 TP 发送侧流控状态机（SendActivity RTS 模式发起，RX 侧喂 CTS/EOM/Abort）
    private final com.smalleryuan.pcan.j1939.TPSender tpSender =
            com.smalleryuan.pcan.j1939.TPSender.getInstance();

    // J1939 网络管理：本机身份（SA/NAME）+ 地址请求应答 + 地址冲突处理
    private final com.smalleryuan.pcan.j1939.AddressManager addressManager =
            com.smalleryuan.pcan.j1939.AddressManager.getInstance();
    private static final String J1939_ADDR_PREFS = "j1939_addr";
    private View j1939NetworkContent;
    private EditText etJ1939Sa;
    private EditText etJ1939Name;
    private TextView tvJ1939Devices;
    private final java.util.Random j1939Random = new java.util.Random();

    // DM1 活跃故障码实时监控（PGN 0xFECA）+ DM2 历史故障码（PGN 0xFECB）
    private final com.smalleryuan.pcan.j1939.Dm1Monitor dm1Monitor =
            new com.smalleryuan.pcan.j1939.Dm1Monitor();
    private final com.smalleryuan.pcan.j1939.Dm1Monitor dm2History =
            new com.smalleryuan.pcan.j1939.Dm1Monitor(0xFECB);
    private View dm1MonitorContent;
    private TextView tvDm1Summary;
    private TextView tvDm1List;
    private TextView tvDm2Summary;
    private TextView tvDm2List;

    private static final int REQ_PICK_DBC = 1001;
    private static final String DBC_PREFS = "dbc";
    private static final String DBC_PREF_URI = "uri";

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
                int deleted = dbHelper.deleteOldRecords(cutoff);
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
            // TP 发送侧超时检查（WAIT_CTS 重发 RTS / WAIT_EOM 无应答标记）
            List<CANFrame> timeoutFrames = tpSender.checkTimeout(System.currentTimeMillis());
            if (timeoutFrames != null && !timeoutFrames.isEmpty()) {
                writeJ1939Frames(timeoutFrames, 0);
            }
            // 功能页 J1939 面板展开时刷新在线设备列表
            if (functionPage != null && functionPage.getVisibility() == View.VISIBLE
                    && j1939NetworkContent != null
                    && j1939NetworkContent.getVisibility() == View.VISIBLE) {
                refreshJ1939DeviceList();
            }
            // 功能页 DM1 面板展开时刷新活跃故障列表
            if (functionPage != null && functionPage.getVisibility() == View.VISIBLE
                    && dm1MonitorContent != null
                    && dm1MonitorContent.getVisibility() == View.VISIBLE) {
                refreshDmList();
            }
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
    private FilterConfigRepository filterConfigRepository;
    private DBHelper dbHelper;
    private com.smalleryuan.pcan.ui.LogManagerController logManagerController;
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

    // CAN ID 过滤器：精确/范围/掩码规则，解析与匹配线程安全（热路径无锁）
    private final com.smalleryuan.pcan.filter.CanIdFilter idFilter = new com.smalleryuan.pcan.filter.CanIdFilter();

    // ---------------- 过滤规则列表（勾选式 UI）----------------
    // 数据源是 filterEntries（仅 UI 线程访问）；每次变更后重建"选中规则"表达式文本，
    // 通过 idFilter.parse() 整体替换快照，供 RX 轮询线程无锁匹配。
    /** 过滤规则条目 */
    private static class FilterEntry {
        static final int TYPE_EXACT = 0, TYPE_RANGE = 1, TYPE_MASK = 2;
        final String text;            // 显示/持久化文本，如 "123" / "100-1FF" / "300:7F0"
        final int type;
        final int lo;                 // 精确=ID；范围=下界；掩码=value
        final int hi;                 // 精确=ID；范围=上界；掩码=mask
        boolean selected;
        FilterEntry(String text, int type, int lo, int hi, boolean selected) {
            this.text = text;
            this.type = type;
            this.lo = lo;
            this.hi = hi;
            this.selected = selected;
        }
    }
    private final java.util.List<FilterEntry> filterEntries = new java.util.ArrayList<>(); // 仅 UI 线程
    private View filterDetail;
    private android.widget.LinearLayout llFilterList;
    private Button btnFilterExpand;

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
        filterConfigRepository = new FilterConfigRepository(pcanDatabase.filterConfigDao());
        dbHelper = new DBHelper(this);

        // 初始化定时任务管理器（TimerManager 内部会动态从 holder 取 pcan 实例，无需传入）
        TimerManager.getInstance().init(pcanDatabase);
        TimerManager.getInstance().setGlobalPaused(false);

        // 加载本机 J1939 身份（SA/NAME），无保存值时用默认身份
        android.content.SharedPreferences j1939AddrPrefs =
                getSharedPreferences(J1939_ADDR_PREFS, MODE_PRIVATE);
        addressManager.setIdentity(
                j1939AddrPrefs.getInt("sa", com.smalleryuan.pcan.j1939.AddressManager.DEFAULT_MY_SA),
                j1939AddrPrefs.getLong("name", com.smalleryuan.pcan.j1939.AddressManager.DEFAULT_MY_NAME));

        initSidebar();
        initDebugPage();
        initFunctionPage();
        initDebugFrameInjector();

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
            String savedFilterText = filterConfigRepository.getFilterText();
            boolean savedMergeEnabled = filterConfigRepository.isMergeEnabled();
            boolean savedFilterEnabled = filterConfigRepository.isFilterEnabled();
            uiHandler.post(() -> {
                // 持久化的规则文本恢复为"已选中"的规则条目
                String saved = savedFilterText == null ? "" : savedFilterText.trim();
                for (String part : saved.split("[,，\\s]+")) {
                    if (part.isEmpty()) continue;
                    FilterEntry e = parseFilterPart(part);
                    if (e == null) continue;
                    e.selected = true;
                    filterEntries.add(e);
                }
                idFilter.parse(saved);
                mergeModeEnabled = savedMergeEnabled;
                cbMergeFrames.setChecked(savedMergeEnabled);
                filterEnabled = savedFilterEnabled;
                cbFilterEnabled.setChecked(savedFilterEnabled);
                updateFilterStatusText();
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
        cbFilterEnabled = findViewById(R.id.cb_filter_enabled);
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
        cbJ1939 = findViewById(R.id.cb_j1939);
        btnLoadDbc = findViewById(R.id.btn_load_dbc);
        tvDbcStatus = findViewById(R.id.tv_dbc_status);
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
        // 长按日志项弹出过滤菜单（暂停后使用最方便：画面静止便于定位）
        liveListAdapter.setOnItemLongClickListener((item, position) -> {
            showFrameFilterMenu(item.frameId, item.isExtended, item.type);
            return true;
        });
        mergedAdapter.setOnItemLongClickListener((item, position) -> {
            showFrameFilterMenu(item.frameId, item.isExtended, item.type);
            return true;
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
                dbHelper.clearAllLogs();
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

        filterDetail = findViewById(R.id.filter_detail);
        llFilterList = findViewById(R.id.ll_filter_list);
        btnFilterExpand = findViewById(R.id.btn_filter_expand);
        btnFilterExpand.setOnClickListener(v -> {
            boolean show = filterDetail.getVisibility() != View.VISIBLE;
            filterDetail.setVisibility(show ? View.VISIBLE : View.GONE);
            btnFilterExpand.setText(show ? "折叠" : "展开");
            if (show) buildFilterListUi();
        });
        findViewById(R.id.btn_add_filter).setOnClickListener(v -> addFilterFromInput());
        findViewById(R.id.btn_filter_unselect).setOnClickListener(v -> unselectAllFilterEntries());
        cbFilterEnabled.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked == filterEnabled) return; // 启动加载配置时的回调，忽略
            filterEnabled = isChecked;
            updateFilterStatusText();
            dbExecutor.execute(() -> filterConfigRepository.setFilterEnabled(isChecked));
            Toast.makeText(this, isChecked ? "过滤已启用" : "过滤已禁用，全部帧放行", Toast.LENGTH_SHORT).show();
        });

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

        cbJ1939.setOnCheckedChangeListener((buttonView, isChecked) -> {
            showJ1939 = isChecked;
            liveListAdapter.setShowJ1939(isChecked);
            mergedAdapter.setShowJ1939(isChecked);
            tpAssembler.reset();
        });

        // DBC 文件加载：点击选择文件，解析后全局可用，重启自动恢复
        btnLoadDbc.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_PICK_DBC);
        });
        restoreDbcFromPrefs();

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

                byte[] dataCopy = null;
                if (configData != null && dataLen > 0) {
                    dataCopy = new byte[dataLen];
                    System.arraycopy(configData, 0, dataCopy, 0, dataLen);
                }

                handleTxDisplay(config.frameId, config.isExtended, dataCopy, dataLen);
            } catch (Exception e) {
                Log.e(TAG, "secondaryListener error", e);
            }
        });

        TimerManager.getInstance().setExternalTxListener((canId, isExtended, data) -> {
            try {
                // 外部发送（J1939 面板等）与 8 通道槽位同样计入 TX 统计与显示
                frameCount.incrementAndGet();
                txCount.incrementAndGet();
                lastTxTimeMs = System.currentTimeMillis();

                if (!showTxEnabled) return;
                handleTxDisplay(canId, isExtended, data, data != null ? data.length : 0);
            } catch (Exception e) {
                Log.e(TAG, "externalTxListener error", e);
            }
        });
    }

    /**
     * TX 帧显示路径（后台线程调用）：合并列表 upsert、非合并环形缓冲、位图弹窗刷新。
     * 注意：不写日志数据库，数据库写入由发送方（TimerManager.sendOnce / SendActivity J1939 面板）负责。
     */
    private void handleTxDisplay(int finalFrameId, boolean finalIsExtended, byte[] finalDataCopy, int finalDataLen) {
        long nowMs = System.currentTimeMillis();
        long nowUs = nowMs * 1000L;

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
    }

    /**
     * 调试构建专用：广播注入 RX 帧（模拟器无 USB 设备时验证 UI/协议路径，release 构建为空操作）。
     * 用法：
     * adb shell am broadcast -a com.smalleryuan.pcan.DEBUG_INJECT \
     *   --es id "0CF00400" --es data "0102030405060708" --ei count 5 --ei interval_ms 100
     * id 为 16 进制 CAN ID（默认按扩展帧注入，std=true 时按标准帧）；
     * data 为 16 进制数据（可含空格）；count 缺省 1；interval_ms 缺省 100。
     */
    private void initDebugFrameInjector() {
        // debug 构建（FLAG_DEBUGGABLE）才注册注入器，release 构建为空操作
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        android.content.BroadcastReceiver receiver = new android.content.BroadcastReceiver() {
            private final java.util.concurrent.ExecutorService injector =
                    java.util.concurrent.Executors.newSingleThreadExecutor();

            @Override
            public void onReceive(android.content.Context context, android.content.Intent intent) {
                if (!"com.smalleryuan.pcan.DEBUG_INJECT".equals(intent.getAction())) return;
                String idHex = intent.getStringExtra("id");
                if (idHex == null || idHex.isEmpty()) return;
                try {
                    final int id = (int) Long.parseLong(idHex.trim().replace("0x", "").replace("0X", ""), 16);
                    final boolean ext = !intent.getBooleanExtra("std", false);
                    final byte[] data = parseDebugHex(intent.getStringExtra("data"));
                    final int dlc = data.length;
                    final int count = Math.max(1, intent.getIntExtra("count", 1));
                    final long intervalMs = Math.max(0, intent.getIntExtra("interval_ms", 100));
                    final long tsBase = System.currentTimeMillis() * 1000;
                    injector.execute(() -> {
                        for (int i = 0; i < count; i++) {
                            processReceivedFrame(id, ext, dlc, data, tsBase + i * intervalMs * 1000, true);
                            if (intervalMs > 0) {
                                try {
                                    Thread.sleep(intervalMs);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        }
                    });
                } catch (NumberFormatException e) {
                    Log.w(TAG, "debug inject: bad id " + idHex);
                }
            }
        };
        androidx.core.content.ContextCompat.registerReceiver(this, receiver,
                new android.content.IntentFilter("com.smalleryuan.pcan.DEBUG_INJECT"),
                androidx.core.content.ContextCompat.RECEIVER_EXPORTED);
    }

    private static byte[] parseDebugHex(String hex) {
        if (hex == null) return new byte[0];
        String s = hex.replace(" ", "").replace("0x", "").replace("0X", "");
        if (s.length() % 2 != 0) s = "0" + s;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private void initFunctionPage() {
        functionPage = findViewById(R.id.page_function);

        logManagerController = new com.smalleryuan.pcan.ui.LogManagerController(this, dbHelper, dbExecutor, queryExecutor, uiHandler, functionPage);
        logManagerController.bind();

        // J1939 网络管理面板
        j1939NetworkContent = functionPage.findViewById(R.id.j1939_network_content);
        etJ1939Sa = functionPage.findViewById(R.id.et_j1939_sa);
        etJ1939Name = functionPage.findViewById(R.id.et_j1939_name);
        tvJ1939Devices = functionPage.findViewById(R.id.tv_j1939_devices);
        Button btnJ1939Network = functionPage.findViewById(R.id.btn_j1939_network);
        Button btnJ1939Claim = functionPage.findViewById(R.id.btn_j1939_claim);
        Button btnJ1939Request = functionPage.findViewById(R.id.btn_j1939_request);
        btnJ1939Network.setOnClickListener(v -> {
            boolean show = j1939NetworkContent.getVisibility() != View.VISIBLE;
            j1939NetworkContent.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) {
                loadJ1939IdentityInputs();
                refreshJ1939DeviceList();
            }
        });
        btnJ1939Claim.setOnClickListener(v -> onJ1939ClaimClicked());
        btnJ1939Request.setOnClickListener(v -> onJ1939RequestClicked());

        // DM1 故障监控面板
        dm1MonitorContent = functionPage.findViewById(R.id.dm1_monitor_content);
        tvDm1Summary = functionPage.findViewById(R.id.tv_dm1_summary);
        tvDm1List = functionPage.findViewById(R.id.tv_dm1_list);
        tvDm2Summary = functionPage.findViewById(R.id.tv_dm2_summary);
        tvDm2List = functionPage.findViewById(R.id.tv_dm2_list);
        Button btnDm1Monitor = functionPage.findViewById(R.id.btn_dm1_monitor);
        btnDm1Monitor.setOnClickListener(v -> {
            boolean show = dm1MonitorContent.getVisibility() != View.VISIBLE;
            dm1MonitorContent.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) refreshDmList();
        });
        Button btnDm3Clear = functionPage.findViewById(R.id.btn_dm3_clear);
        btnDm3Clear.setOnClickListener(v -> onDm3ClearClicked());
    }

    private void loadJ1939IdentityInputs() {
        etJ1939Sa.setText(String.format("0x%02X", addressManager.getMySa()));
        etJ1939Name.setText(String.format("%016X", addressManager.getMyName()));
    }

    private static int parseHexInt(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        return Integer.parseInt(s, 16);
    }

    private static long parseHexLong(String s) {
        s = s.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        return Long.parseLong(s, 16);
    }

    /** 声明地址：校验输入 → 保存身份 → 立即广播 Address Claimed */
    private void onJ1939ClaimClicked() {
        int sa;
        long name;
        try {
            sa = parseHexInt(etJ1939Sa.getText().toString());
        } catch (Exception e) {
            Toast.makeText(this, "SA 格式错误（16进制）", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sa < 0 || sa > 253) {
            Toast.makeText(this, "SA 需在 0x00~0xFD", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            name = parseHexLong(etJ1939Name.getText().toString());
        } catch (Exception e) {
            Toast.makeText(this, "NAME 格式错误（16位HEX）", Toast.LENGTH_SHORT).show();
            return;
        }
        if (name == 0 || name == -1L) {
            Toast.makeText(this, "NAME 非法（0 与全F 为保留值）", Toast.LENGTH_SHORT).show();
            return;
        }
        addressManager.setIdentity(sa, name);
        getSharedPreferences(J1939_ADDR_PREFS, MODE_PRIVATE).edit()
                .putInt("sa", sa).putLong("name", name).apply();
        writeJ1939Frames(addressManager.buildClaimFrames(), 0);
        Toast.makeText(this, String.format("已声明 SA=0x%02X", sa), Toast.LENGTH_SHORT).show();
        loadJ1939IdentityInputs();
        refreshJ1939DeviceList();
    }

    /** 请求全网声明：向广播地址发送 Request(Address Claimed)，各节点将随机延时回应 */
    private void onJ1939RequestClicked() {
        List<CANFrame> frames = com.smalleryuan.pcan.j1939.J1939Encoder.buildRequestFrames(
                com.smalleryuan.pcan.j1939.AddressManager.CLAIM_PRIORITY,
                com.smalleryuan.pcan.j1939.J1939Encoder.PGN_ADDRESS_CLAIMED,
                0xFF, addressManager.getMySa());
        if (frames.isEmpty()) {
            Toast.makeText(this, "请求帧生成失败", Toast.LENGTH_SHORT).show();
            return;
        }
        writeJ1939Frames(frames, 0);
        Toast.makeText(this, "已发送全网声明请求", Toast.LENGTH_SHORT).show();
    }

    /** 经单调度线程串行写出（可延时），并通知 TX 统计 */
    private void writeJ1939Frames(List<CANFrame> frames, long delayMs) {
        TimerManager.getInstance().executeOnSchedulerDelayed(() -> {
            IPCANDevice dev = PCANDeviceHolder.getInstance().getDevice();
            if (dev == null || !dev.isOpened()) return;
            for (CANFrame f : frames) {
                dev.write(f);
                TimerManager.getInstance().notifyExternalTx(f.id, f.isExtended, f.data);
            }
        }, delayMs);
    }

    /** 刷新在线设备列表（本机身份 + Address Claim 地址表） */
    private void refreshJ1939DeviceList() {
        if (tvJ1939Devices == null) return;
        StringBuilder sb = new StringBuilder();
        com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimedInfo me =
                com.smalleryuan.pcan.j1939.J1939Decoder.fromNameValue(addressManager.getMyName());
        sb.append(String.format("本机 SA:0x%02X %s%n", addressManager.getMySa(), me.toText()));
        java.util.Map<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> claims =
                com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.getInstance().getClaims();
        if (claims.isEmpty()) {
            sb.append("（暂无其他设备声明）");
        } else {
            java.util.Map<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> sorted =
                    new java.util.TreeMap<>(claims);
            java.text.SimpleDateFormat fmt =
                    new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault());
            for (java.util.Map.Entry<Integer, com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.Entry> e : sorted.entrySet()) {
                com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimedInfo info =
                        com.smalleryuan.pcan.j1939.J1939Decoder.fromNameValue(e.getValue().name);
                int sa = e.getKey();
                String saName = com.smalleryuan.pcan.j1939.J1939Decoder.saName(sa);
                sb.append(String.format("SA:0x%02X %s %s [%s]%n", sa,
                        saName.isEmpty() ? "" : saName, info.toText(),
                        fmt.format(new java.util.Date(e.getValue().timestampMs))));
            }
        }
        tvJ1939Devices.setText(sb.toString());
    }

    /** 刷新 DM1/DM2 故障列表（汇总行 + 多行明细） */
    private void refreshDmList() {
        if (tvDm1Summary == null || tvDm1List == null) return;
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault());
        List<com.smalleryuan.pcan.j1939.Dm1Monitor.DtcWithSource> snap = dm1Monitor.getSnapshot();
        tvDm1Summary.setText("活跃故障：" + snap.size());
        tvDm1List.setText(formatDmSnapshot(snap, fmt, true));
        List<com.smalleryuan.pcan.j1939.Dm1Monitor.DtcWithSource> hist = dm2History.getSnapshot();
        if (tvDm2Summary != null && tvDm2List != null) {
            tvDm2Summary.setText("历史故障：" + hist.size());
            tvDm2List.setText(formatDmSnapshot(hist, fmt, false));
        }
    }

    /** DM 快照 → 多行明细（dm1 显示活跃样式，dm2 显示历史样式） */
    private static String formatDmSnapshot(List<com.smalleryuan.pcan.j1939.Dm1Monitor.DtcWithSource> snap,
                                           java.text.SimpleDateFormat fmt, boolean active) {
        if (snap.isEmpty()) return active ? "（无活跃故障）" : "（无历史故障）";
        StringBuilder sb = new StringBuilder();
        for (com.smalleryuan.pcan.j1939.Dm1Monitor.DtcWithSource d : snap) {
            String spnName = com.smalleryuan.pcan.j1939.Dm1Monitor.spnName(d.record.spn);
            String fmiName = com.smalleryuan.pcan.j1939.Dm1Monitor.fmiName(d.record.fmi);
            sb.append(String.format("SPN:%d%s FMI:%d%s OC:%d SA:0x%02X 首发:%s%n",
                    d.record.spn, spnName.isEmpty() ? "" : "(" + spnName + ")",
                    d.record.fmi, fmiName.isEmpty() ? "" : "(" + fmiName + ")",
                    d.record.oc, d.sa,
                    fmt.format(new java.util.Date(d.record.firstSeenMs))));
        }
        return sb.toString();
    }

    /** 清除历史故障：广播 DM3（PGN 0xFECC），目标 ECU 清除其 DM2 记录 */
    private void onDm3ClearClicked() {
        List<CANFrame> frames = com.smalleryuan.pcan.j1939.J1939Encoder.buildDm3ClearFrames(
                6, 0xFF, addressManager.getMySa());
        if (frames.isEmpty()) {
            Toast.makeText(this, "DM3 帧生成失败", Toast.LENGTH_SHORT).show();
            return;
        }
        writeJ1939Frames(frames, 0);
        Toast.makeText(this, "已广播 DM3 清除请求", Toast.LENGTH_SHORT).show();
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

    /** 手动添加过滤规则（解析输入框，支持逗号/空格分隔多条） */
    private void addFilterFromInput() {
        String input = etFilterIds.getText().toString().trim();
        if (input.isEmpty()) {
            Toast.makeText(this, "请输入过滤规则", Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<String> invalid = new java.util.ArrayList<>();
        boolean changed = false;
        for (String part : input.split("[,，\\s]+")) {
            if (part.isEmpty()) continue;
            FilterEntry e = parseFilterPart(part);
            if (e == null) { invalid.add(part); continue; }
            e.selected = true;
            FilterEntry existing = findFilterEntry(e.text);
            if (existing != null) {
                existing.selected = true;
            } else {
                filterEntries.add(e);
            }
            changed = true;
        }
        if (!invalid.isEmpty()) {
            Toast.makeText(this, "无效条目(忽略): " + String.join(" ", invalid), Toast.LENGTH_LONG).show();
        }
        if (changed) {
            etFilterIds.setText("");
            applyRulesSnapshot();
            buildFilterListUi();
        }
    }

    /** 解析单条规则文本（精确/范围/掩码），非法返回 null */
    private FilterEntry parseFilterPart(String partRaw) {
        String part = partRaw.trim().toUpperCase(java.util.Locale.ROOT);
        if (part.isEmpty()) return null;
        int dash = part.indexOf('-');
        int colon = part.indexOf(':');
        try {
            if (dash > 0 && part.indexOf('-', dash + 1) < 0) {
                int lo = Integer.parseInt(part.substring(0, dash).trim(), 16);
                int hi = Integer.parseInt(part.substring(dash + 1).trim(), 16);
                if (lo > hi) { int t = lo; lo = hi; hi = t; }
                return new FilterEntry(part, FilterEntry.TYPE_RANGE, lo, hi, false);
            } else if (colon > 0 && part.indexOf(':', colon + 1) < 0) {
                int value = Integer.parseInt(part.substring(0, colon).trim(), 16);
                int mask = Integer.parseInt(part.substring(colon + 1).trim(), 16);
                if (value < 0 || mask < 0) return null;
                return new FilterEntry(part, FilterEntry.TYPE_MASK, value, mask, false);
            } else {
                int id = Integer.parseInt(part, 16);
                if (id < 0) return null;
                String hex = Integer.toHexString(id).toUpperCase(java.util.Locale.ROOT);
                return new FilterEntry(hex, FilterEntry.TYPE_EXACT, id, id, false);
            }
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private FilterEntry findFilterEntry(String text) {
        for (FilterEntry e : filterEntries) {
            if (e.text.equals(text)) return e;
        }
        return null;
    }

    /** 规则变更后：重建匹配快照 + 持久化 + 刷新状态文本 */
    private void applyRulesSnapshot() {
        StringBuilder sb = new StringBuilder();
        for (FilterEntry e : filterEntries) {
            if (e.selected) {
                if (sb.length() > 0) sb.append(",");
                sb.append(e.text);
            }
        }
        String text = sb.toString();
        idFilter.parse(text);
        updateFilterStatusText();
        saveFilterConfig(text);
    }

    private void unselectAllFilterEntries() {
        boolean changed = false;
        for (FilterEntry e : filterEntries) {
            if (e.selected) { e.selected = false; changed = true; }
        }
        if (changed) {
            applyRulesSnapshot();
            buildFilterListUi();
            Toast.makeText(this, "已全不选，显示全部帧", Toast.LENGTH_SHORT).show();
        }
    }

    private void removeFilterEntry(FilterEntry entry) {
        filterEntries.remove(entry);
        applyRulesSnapshot();
        buildFilterListUi();
    }

    // ---------------- 长按报文加入过滤 ----------------

    /** 长按日志行弹出菜单：添加到过滤（默认选中）/ 只看这个 ID / 复制 ID */
    private void showFrameFilterMenu(int frameId, boolean isExtended, String type) {
        String hex = "0x" + Integer.toHexString(frameId).toUpperCase(java.util.Locale.ROOT);
        new AlertDialog.Builder(this)
                .setTitle(hex + (isExtended ? " (EXT)" : " (STD)") + " " + type)
                .setItems(new String[]{
                        "添加到过滤（选中）",
                        "只看这个 ID",
                        "复制 ID",
                        "信号曲线"
                }, (dialog, which) -> {
                    if (which == 0) {
                        addFilterExactId(frameId, false);
                    } else if (which == 1) {
                        addFilterExactId(frameId, true);
                    } else if (which == 2) {
                        android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                getSystemService(Context.CLIPBOARD_SERVICE);
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("CAN ID", hex));
                        Toast.makeText(this, "已复制 " + hex, Toast.LENGTH_SHORT).show();
                    } else {
                        // 信号曲线：需该 ID 已加载 DBC 信号定义
                        com.smalleryuan.pcan.dbc.DbcParser.DbcFile dbcFile =
                                com.smalleryuan.pcan.dbc.DbcHolder.get();
                        com.smalleryuan.pcan.dbc.DbcParser.DbcMessage msg =
                                dbcFile != null ? dbcFile.find(frameId) : null;
                        if (msg == null || msg.signals.isEmpty()) {
                            Toast.makeText(this, "该 ID 无 DBC 信号定义，请先加载 DBC", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        android.content.Intent it = new android.content.Intent(this,
                                SignalCurveActivity.class);
                        it.putExtra("frameId", frameId);
                        startActivity(it);
                    }
                })
                .show();
    }

    /**
     * 把精确 ID 加入过滤列表。
     * @param onlyThis true=清掉其他选中项只留它（"只看这个 ID"）
     */
    private void addFilterExactId(int id, boolean onlyThis) {
        String hex = Integer.toHexString(id).toUpperCase(java.util.Locale.ROOT);
        if (onlyThis) {
            for (FilterEntry e : filterEntries) {
                e.selected = false;
            }
        }
        FilterEntry existing = findFilterEntry(hex);
        if (existing != null) {
            existing.selected = true;
        } else {
            FilterEntry e = parseFilterPart(hex);
            if (e == null) return;
            e.selected = true;
            filterEntries.add(e);
        }
        applyRulesSnapshot();
        if (filterDetail != null && filterDetail.getVisibility() == View.VISIBLE) {
            buildFilterListUi();
        }
        Toast.makeText(this, onlyThis ? "已设为只看 " + hex : "已加入过滤并选中: " + hex,
                Toast.LENGTH_SHORT).show();
    }

    /** 重建展开区的规则列表 UI（按添加顺序显示） */
    private void buildFilterListUi() {
        llFilterList.removeAllViews();
        for (FilterEntry e : filterEntries) {
            addFilterRow(e);
        }
        if (filterEntries.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("暂无规则。暂停后长按报文行可把该 ID 加入过滤（默认选中）；也可在下方手动输入。");
            tv.setTextSize(11);
            int hintPad = (int) (8 * getResources().getDisplayMetrics().density);
            tv.setPadding(hintPad, hintPad * 2, hintPad, hintPad * 2);
            llFilterList.addView(tv);
        }
    }

    private void addFilterRow(FilterEntry e) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) (4 * getResources().getDisplayMetrics().density), 0,
                (int) (4 * getResources().getDisplayMetrics().density));

        CheckBox cb = new CheckBox(this);
        cb.setText(e.text);
        cb.setTextSize(12);
        cb.setChecked(e.selected);
        android.widget.LinearLayout.LayoutParams cbLp = new android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        cb.setLayoutParams(cbLp);
        cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked == e.selected) return; // 重建列表时的回调，忽略
            e.selected = isChecked;
            applyRulesSnapshot(); // 只刷新状态与快照，不重建列表
        });
        row.addView(cb);

        TextView del = new TextView(this);
        del.setText("✕");
        del.setTextSize(14);
        int pad = (int) (10 * getResources().getDisplayMetrics().density);
        del.setPadding(pad, 0, pad, 0);
        del.setOnClickListener(v -> removeFilterEntry(e));
        row.addView(del);

        llFilterList.addView(row);
    }

    private void saveFilterConfig(String filterText) {
        final boolean mergeEnabled = cbMergeFrames.isChecked();
        final boolean filterOn = cbFilterEnabled.isChecked();
        dbExecutor.execute(() -> {
            filterConfigRepository.setFilterText(filterText);
            filterConfigRepository.setMergeEnabled(mergeEnabled);
            filterConfigRepository.setFilterEnabled(filterOn);
        });
    }

    private boolean matchesFilter(int id) {
        if (!filterEnabled) return true;
        return idFilter.matches(id);
    }

    /** 根据使能状态和生效规则数更新过滤状态文本（主线程调用） */
    private void updateFilterStatusText() {
        if (!filterEnabled) {
            tvFilterStatus.setText("已禁用");
            return;
        }
        int n = 0;
        for (FilterEntry e : filterEntries) {
            if (e.selected) n++;
        }
        tvFilterStatus.setText(n == 0 ? "全部显示" : n + "条生效");
    }

    // ---------------- DBC 加载 ----------------

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_DBC && resultCode == RESULT_OK && data != null
                && data.getData() != null) {
            android.net.Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception e) {
                Log.w(TAG, "takePersistableUriPermission failed", e);
            }
            loadDbcFromUri(uri, true);
        }
    }

    private void loadDbcFromUri(android.net.Uri uri, boolean saveToPrefs) {
        executor.execute(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                String text = new String(buf.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
                String fileName = queryDbcFileName(uri);
                com.smalleryuan.pcan.dbc.DbcParser.DbcFile file =
                        com.smalleryuan.pcan.dbc.DbcParser.parse(text);
                com.smalleryuan.pcan.dbc.DbcHolder.set(file, fileName);
                uiHandler.post(() -> updateDbcStatus());
                if (saveToPrefs) {
                    getSharedPreferences(DBC_PREFS, MODE_PRIVATE).edit()
                            .putString(DBC_PREF_URI, uri.toString()).apply();
                }
                Log.i(TAG, "DBC loaded: " + fileName + ", messages=" + file.messages.size());
            } catch (Exception e) {
                Log.e(TAG, "DBC load failed", e);
                uiHandler.post(() -> {
                    com.smalleryuan.pcan.dbc.DbcHolder.set(null, "");
                    updateDbcStatus();
                    Toast.makeText(this, "DBC 解析失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private String queryDbcFileName(android.net.Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String name = c.getString(idx);
                    if (name != null && !name.isEmpty()) return name;
                }
            }
        } catch (Exception ignored) {
        }
        return "DBC";
    }

    private void restoreDbcFromPrefs() {
        String uriStr = getSharedPreferences(DBC_PREFS, MODE_PRIVATE).getString(DBC_PREF_URI, null);
        if (uriStr == null) return;
        android.net.Uri uri = android.net.Uri.parse(uriStr);
        executor.execute(() -> {
            try {
                getContentResolver().openInputStream(uri).close();
                loadDbcFromUri(uri, false);
            } catch (Exception e) {
                Log.w(TAG, "DBC restore skipped (permission lost)", e);
                getSharedPreferences(DBC_PREFS, MODE_PRIVATE).edit().remove(DBC_PREF_URI).apply();
            }
        });
    }

    private void updateDbcStatus() {
        if (com.smalleryuan.pcan.dbc.DbcHolder.isLoaded()) {
            tvDbcStatus.setText(com.smalleryuan.pcan.dbc.DbcHolder.fileName()
                    + "(" + com.smalleryuan.pcan.dbc.DbcHolder.get().messages.size() + "条)");
        } else {
            tvDbcStatus.setText("未加载");
        }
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
                        // RX 计数与指示灯统计全部收到的帧（过滤只影响实时显示，不影响统计）
                        frameCount.incrementAndGet();
                        rxCount.incrementAndGet();
                        lastRxTimeMs = System.currentTimeMillis();

                        boolean passesFilter = matchesFilter(frame.id);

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
                        processReceivedFrame(fId, fExt, fDlc, fData, frame.timestampUs, passesFilter);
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

    private void processReceivedFrame(int fId, boolean fExt, int fDlc, byte[] fData, long timestampUs,
                                      boolean passesFilter) {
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

        // 全帧入库：被过滤的帧也写数据库（导出/历史可查完整数据），只是不进实时显示
        enqueueInsert(entity);

        // 信号曲线采样（订阅了该 ID 时提取 DBC 物理值，独立于过滤）
        com.smalleryuan.pcan.curve.CurveDataHub.getInstance().onFrame(fId, safeData, fDlc, nowMs);

        // 显示层过滤：实时列表/合并模式/J1939重组/位图弹窗只处理通过过滤的帧
        if (!passesFilter) return;

        // 合并模式：将更新 post 到 UI 线程，保证 mergedItems 只在 UI 线程访问
        if (mergeModeEnabled) {
            final String finalDataStr = dataStr;
            uiHandler.post(() -> upsertMergedItem(fId, fExt, "RX",
                    curCount, intervalUs, nowMs, fDlc, safeData, finalDataStr));
        }

        // 写入非合并模式环形缓冲
        liveBuffer.add(entity);

        // J1939 处理（勾选J1939时对RX扩展帧生效）：地址表记录 + 本机网络管理 + TP 重组
        if (showJ1939 && fExt && safeData.length > 0) {
            com.smalleryuan.pcan.j1939.J1939Decoder.Info jInfo =
                    com.smalleryuan.pcan.j1939.J1939Decoder.decode(fId);
            // Address Claimed（PGN 0xEE00）：自动记录 SA → NAME 地址表，并做本机冲突处理
            if (jInfo.pgn == 0xEE00 && fDlc >= 8) {
                com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimedInfo claim =
                        com.smalleryuan.pcan.j1939.J1939Decoder.decodeAddressClaimed(safeData, fDlc);
                if (claim != null) {
                    com.smalleryuan.pcan.j1939.J1939Decoder.AddressClaimTable.getInstance()
                            .put(jInfo.sa, claim.name, nowMs);
                    // 地址冲突（SA 与本机相同且 NAME 不同）：对端 NAME 更小（优先级高）时
                    // 本机自动换 128~247 段空闲地址并重新声明
                    List<CANFrame> newClaim = addressManager.handleClaim(jInfo.sa, claim.name, nowMs);
                    if (newClaim != null) {
                        writeJ1939Frames(newClaim, j1939Random.nextInt(
                                com.smalleryuan.pcan.j1939.AddressManager.RESPONSE_DELAY_MAX_MS));
                    }
                }
            } else if (jInfo.pgn == 0xEA00 && fDlc >= 3) {
                // Request（PGN 0xEA00）：请求 Address Claimed 且目标为本机/全网 →
                // 随机 0~150ms 延时后广播本机声明（J1939-21）
                int reqPgn = (safeData[0] & 0xFF) | (safeData[1] & 0xFF) << 8 | (safeData[2] & 0xFF) << 16;
                List<CANFrame> claimResp = addressManager.handleRequest(jInfo.pduSpecific, reqPgn);
                if (claimResp != null) {
                    writeJ1939Frames(claimResp, j1939Random.nextInt(
                            com.smalleryuan.pcan.j1939.AddressManager.RESPONSE_DELAY_MAX_MS));
                }
            }
            // DM1/DM2：喂入故障码监控（活跃 + 历史）
            if (jInfo.pgn == 0xFECA) {
                dm1Monitor.feed(fId, safeData, fDlc, nowMs);
            } else if (jInfo.pgn == 0xFECB) {
                dm2History.feed(fId, safeData, fDlc, nowMs);
            }
            com.smalleryuan.pcan.j1939.J1939Decoder.Completed tpDone =
                    tpAssembler.feed(fId, safeData, fDlc, nowMs);
            // TP.CM 流控（CTS/EOM/Abort）同时驱动发送侧状态机（SendActivity RTS 会话）
            if (jInfo.pgn == com.smalleryuan.pcan.j1939.J1939Encoder.PGN_TP_CM) {
                List<CANFrame> senderOut = tpSender.feed(fId, safeData, fDlc, nowMs);
                if (senderOut != null && !senderOut.isEmpty()) {
                    writeJ1939Frames(senderOut, 0);
                }
            }
            // RTS 会话自动应答（CTS/EOM）：切到单调度线程串行写出
            java.util.List<CANFrame> tpResp = tpAssembler.drainResponses();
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
                    uiHandler.post(() -> upsertMergedItem(f.frameId, true, "RX",
                            1, 0, nowMs, f.dlc, f.data, f.dataStr));
                } else {
                    liveBuffer.add(tpEntity);
                }
            }
        }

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
                        dbHelper.insertAll(batch);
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
                dbHelper.insertAll(batch);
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
        if (logManagerController != null) logManagerController.dismissExportProgress();
        executor.shutdownNow();
        dbExecutor.shutdown();
        queryExecutor.shutdown();
        TimerManager.getInstance().stopAll();
        TimerManager.getInstance().setSecondaryListener(null);
        TimerManager.getInstance().setExternalTxListener(null);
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