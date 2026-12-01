# 信号曲线绘制功能调研方案（v1.4.7 规划）

> 状态：调研完成，待确认后实施
> 日期：2026-12-01
> 关联：README「后续规划 · 信号曲线绘制」

## 1. 目标与范围

将 DBC 物理信号值随时间变化实时绘制为曲线（示波器视图），用于观察发动机转速、油门、压力等信号的动态变化趋势。

**本期范围**：
- 单报文（单 CAN ID）下多信号（≤4 条）实时曲线
- 时间窗滚动 + 暂停 + 横向回看
- 前提：该 ID 已加载 DBC 定义（无 DBC 时提示不可用）

**不在本期范围**（留待后续版本）：
- 跨报文混合曲线（不同 ID 信号同屏）
- 曲线导出图片/CSV
- 历史数据库回放曲线

## 2. 现状与约束

| 事实 | 内容 |
|---|---|
| RX 路径 | `MainActivity.processReceivedFrame` 单点入口，已有 J1939/过滤/统计等多处挂钩，后台线程调用 |
| DBC 解码 | `DbcHolder.find(frameId)` → `DbcParser.extractPhysical(data, dataLen, sig)`，单信号提取为几十次位操作，开销微小 |
| 帧率上限 | 500Kbps 满载约 4000 帧/s；实际监控单 ID 通常 ≤100 帧/s，峰值瞬时可能上千 |
| UI 惯例 | 新功能 UI 用自包含自定义 View（项目惯例，禁止引入第三方图表库） |
| 主题 | 固定 Material3 深色主题，语义色 RX 绿 / TX 橙 |
| 验证 | 纯 Java 单测 + debug 注入广播 `DEBUG_INJECT` 模拟器验证 |

## 3. 图表方案对比

| 维度 | 自绘 Canvas（推荐） | MPAndroidChart |
|---|---|---|
| 依赖 | 零依赖，符合项目惯例 | ~500KB AAR，违背"避免第三方依赖"约定 |
| 深色主题 | 完全可控 | 需逐项覆盖默认样式 |
| 实时追加模型 | 自主控制，像素列聚合后每帧绘制点数恒定 | notifyDataSetChanged 全量重绘，高频追加性能一般 |
| 手势缩放/平移 | 需自实现（约 100 行） | 内置 |
| 工作量 | View ~600 行 + 手势 ~100 行 | 集成快但调样式成本高 |
| R8 混淆风险 | 无 | 需额外 keep 规则 |

**结论：自绘 Canvas View**（`SignalCurveView`，自包含、纯 Android API）。理由：需求仅折线+时间轴+手势，自绘实现量可控；项目已有 BitMapDialog 自绘先例；性能模型可控（见 §5 性能预算）。

不选 SurfaceView：刷新率 30fps 足够（曲线变化非高帧率视觉场景），普通 View + `postInvalidateDelayed` 节流即可，省去双线程渲染复杂度。

## 4. 推荐架构与数据流

```
RX 线程                                UI 线程
processReceivedFrame
   │ frameId 匹配已订阅集合？
   ▼
CurveDataHub.onFrame(frameId, data, dlc, tsMs)   ← 单例，RX 侧唯一入口
   │ extractPhysical → (t, v)
   ▼
SeriesBuffer（环形 float 数组，容量 3000 点/信号） ──► SignalCurveView.onDraw()
                                                        │ ① 按可见时间窗取点
                                                        │ ② 像素列 min/max 聚合
                                                        │ ③ drawPath/drawLines
                                                        ▼
                                                    30fps 节流 invalidate
```

- **CurveDataHub**（单例，纯 Java 可测）：`subscribe(frameId)` / `unsubscribeAll()`；内部 `Map<Integer, List<SeriesBuffer>>`；`onFrame` 在 RX 线程同步提取物理值并写入环形缓冲（O(1)，无锁竞争点：单写者 RX 线程 + 读侧快照数组交换）
- **SeriesBuffer**：`float[]` 环形数组（时间戳 long[] + 值 float[]），单写多读通过"写入指针 volatile + 读时复制可见段"保证线程安全
- **SignalCurveView**：只读缓冲快照 → 聚合 → 绘制，UI 线程独占

## 5. 采样与缓冲设计

- **缓冲容量**：每信号 3000 点（≈1 分钟 @ 50Hz，≈3 分钟 @ 16Hz），满后环形覆盖最旧
- **写入节流**：不节流——extractPhysical 开销微小，且丢点会破坏趋势真实性；缓冲容量本身就是时间窗上限
- **绘制降采样（关键）**：屏幕宽 ~1080px，可见点数远大于像素数。按像素列聚合：每列取 **min+max 两点**（防混叠削峰），4 曲线 × 1080 列 × 2 点 ≈ 8640 drawLine 端点/帧，30fps 下完全可行。缩放倍数大时可见点 < 像素列则直接连线
- **Y 轴**：各信号用 DBC min/max 归一化到 0~100%（量纲不同无法共轴），图例显示实时物理值+单位+量程。DBC 无 min/max 时用动态 min/max（窗口内）

## 6. UI 设计

**入口**：监控页长按条目菜单（`showFrameFilterMenu`）新增第 4 项「信号曲线」：
- 该 ID 有 DBC 定义 → 打开 `SignalCurveActivity`
- 无 DBC → Toast 提示"该 ID 无 DBC 定义，请先加载 DBC"

**页面布局**（`SignalCurveActivity`，深色主题）：
```
┌────────────────────────────────────┐
│ 0x0CF004FE EEC1   [暂停] [清空]    │ ← 标题栏 + 操作
│ [✓EngSpeed 8160rpm] [✓Torque -25%] │ ← 信号勾选 chips（≤4）+ 实时值
├────────────────────────────────────┤
│                                    │
│        SignalCurveView             │ ← 曲线区（4 色折线）
│   纵轴 0~100% 刻度 + 时间刻度       │
│                                    │
└────────────────────────────────────┘
```
- 曲线颜色：绿 #4CAF50 / 橙 #FF9800 / 蓝 #2196F3 / 紫 #BA68C8
- 手势：单指横向拖动回看（暂停自动滚动）、双指缩放时间轴、双击恢复实时滚动
- 暂停按钮冻结采集显示（数据仍写入缓冲），便于观察瞬时细节

## 7. 性能预算

| 项目 | 预算 | 依据 |
|---|---|---|
| RX 侧每帧开销 | <5µs | 一次 map 查找 + 一次 extractPhysical + 2 次数组写 |
| 曲线页 CPU | <10% 单核 | 30fps × 8640 端点 drawLines（硬件加速） |
| 内存 | ~100KB | 4 信号 × 3000 点 × (8+4) 字节 |
| UI 刷新 | 30fps 节流 | postInvalidateDelayed(33ms)，与监控页 200ms 刷新互不影响 |

## 8. 单测与验证计划

**纯 Java 单测**（不依赖 Android）：
- SeriesBuffer：环形覆盖、快照一致性、容量边界
- CurveDataHub：订阅/退订、非匹配 ID 忽略、多信号并行写入
- 像素列 min/max 聚合函数：单调递增/振荡/单点窗口

**模拟器验证**：
- `DEBUG_INJECT` 循环注入 EEC1（EngSpeed 随数据字节变化）→ 曲线呈阶梯/正弦形态
- 暂停/回看/缩放手势截图验证
- release 构建冒烟（混淆后手势与渲染正常）

## 9. 实施分期（v1.4.7）

| 阶段 | 内容 | 交付 |
|---|---|---|
| P1 数据层 | SeriesBuffer + CurveDataHub + 聚合函数（纯 Java） | 类 + 单测 ~10 项 |
| P2 绘制 UI | SignalCurveView + SignalCurveActivity + 长按菜单入口 | 页面可用 |
| P3 验证发布 | 注入模拟验证、手势联调、README、build 1.4.7、Gitee 发行 | release |

## 10. 风险与备选

| 风险 | 缓解 |
|---|---|
| 高帧率 ID（>500 帧/s）缓冲 1 分钟只覆盖 6 秒 | 容量可配（构造参数），后续可做按帧率自适应 |
| DBC 无 min/max 时归一化漂移 | 动态量程 + 图例标注当前量程 |
| 手势与暂停状态机复杂 | 状态仅 3 个（实时/回看/暂停），单 View 内聚 |
| 多信号 startBit 重叠（DBC 质量差） | 解码本身按位提取不受影响，不做额外校验 |

**备选方案**（若自绘手势体验不达预期）：引入 MPAndroidChart 仅做回看缩放，实时段仍用自绘——预计不需要，先自绘。
