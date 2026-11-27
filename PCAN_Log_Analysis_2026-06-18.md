# PCAN-USB 接收日志分析报告

## 一、日志整体结论

从 Logcat 看，**USB 层确实在接收数据**，但接收到的全部是 PCAN-USB 固件周期性上报的 **INTERNAL 状态/时间戳帧**，没有出现任何普通 CAN 数据帧。因此 `pcan.read()` 一直返回 `-1`，`pollLoop` 打印 `no frame yet`，界面上没有 RX 数据。

---

## 二、日志关键证据

### 1. 设备打开与端点正确

```
2026-06-18 16:05:54.900  PCANUSB  I  === open === vid=0x0C72 pid=0x000C ifaces=1
2026-06-18 16:05:54.901  PCANUSB  I    ep2: 0x82 IN  maxPkt=64
2026-06-18 16:05:54.902  PCANUSB  I    msg: OUT=0x02 IN=0x82
2026-06-18 16:05:55.107  PCANUSB  I  BUS-ON -> 16
2026-06-18 16:05:55.211  PCANUSB  I  === open OK: BTR=0x001C (500 kbps) ===
```

- 设备是 PCAN-USB classic（VID=0x0C72, PID=0x000C）。
- EP2 IN 端点是 `0x82`，最大包长 64 字节，正确。
- 波特率 500 kbps，BUS-ON 成功。
- 轮询线程已启动：`pollLoop started, isOpened=true`。

### 2. EP2 每 ~1 秒收到 64 字节，但全是 INTERNAL 帧

以其中一包为例：

```
USB RX EP2: len=64 data=02 02 42 04 01 1B DC 40 01 00 00 ...
SL=0x42: internal=true ext=false rtr=false dlc=2
INTERNAL frame skipped: func=0x04 num=0x01 dlc=2
SL=0x40: internal=true ext=false rtr=false dlc=0
INTERNAL frame skipped: func=0x01 num=0x00 dlc=0
```

按当前 `PCANUSB.java` 的解析（也符合 PCAN-USB classic 协议）：

| 字节/字段 | 值 | 含义 |
|---|---|---|
| prefix | 0x02 | 消息格式码 |
| count | 0x02 | 本包包含 2 条记录 |
| 记录1 SL | 0x42 | bit6=1 → **INTERNAL** 帧，DLC=2 |
| 记录1 func | 0x04 | `PCAN_USB_REC_TS`（仅时间戳） |
| 记录1 num | 0x01 | 子类型 |
| 记录1 payload | 0x1B 0xDC | 2 字节时间戳 |
| 记录2 SL | 0x40 | bit6=1 → **INTERNAL** 帧，DLC=0 |
| 记录2 func | 0x01 | `PCAN_USB_REC_ERROR`（错误/状态通知） |
| 记录2 num | 0x00 | 无 payload |

这两个帧都是 PCAN-USB 固件周期性主动上报的，**不是普通 CAN 数据帧**，被跳过是合理的。

### 3. 没有普通 CAN 帧的 SL 值

普通 CAN 数据帧的 `status_len` 字节应该满足：

```
bit6 (INTERNAL) = 0
bit5 (EXT)      = 0/1
bit4 (RTR)      = 0/1
bit0-3 (DLC)    = 0~8
```

即标准帧：`0x00~0x0F`（或带 RTR 的 `0x10~0x1F`），扩展帧：`0x20~0x2F` 等。

日志中反复出现的只有 `0x42` 和 `0x40`，**没有出现 `0x02`、`0x12`、`0x22` 这类普通 CAN 帧的 SL**。因此可以确认：在 Logcat 窗口这段时间内，USB 层没有收到普通 CAN 数据帧。

### 4. MainActivity 过滤层没有收到帧

日志中没有出现：

```
>>> pollLoop: GOT FRAME id=...
>>> pollLoop: frame filtered out id=...
```

说明 `pcan.read()` 一直返回 `-1`，没有帧进入 `matchesFilter()` 或 UI 显示逻辑。问题**不在 UI/过滤层**，而在 PCANUSB 接收层或更底层。

---

## 三、为什么对端发送了，本端却收不到？

既然你确认：
- 本端能发送；
- 对端能收到本端发送的数据；
- 用另一个 CAN 工具能收到对端发送的数据；
- 本端 USB 层能收到固件 internal 帧。

那么总线、波特率、硬件 USB 链路基本正常。收不到普通 CAN 帧只剩以下几种可能：

### 可能性 1：对端发送的帧没有到达本端 PCAN-USB 的 RX 队列（概率 60%）

虽然另一个 CAN 工具能收到对端，但 PCAN-USB 的接收端可能由于以下原因没有拿到：
- 总线终端电阻不对称，导致本端 RX 信号质量差；
- 对端发送速率过快，本端 USB 轮询间隔 500ms，但按日志看 internal 帧都正常，说明 USB 读取正常；
- 对端发送的是扩展帧或 RTR，但日志中对应的 SL 也没有出现；
- 对端发送时，本端 PCAN-USB 处于某种只听/静默状态（虽然 BUS-ON 成功，但可能配置不完整）。

### 可能性 2：普通 CAN 帧被当前协议解析错误地吞掉了（概率 25%）

当前 `decodeFrames()` 的解析假设是：

```
[0x02][count][SL][ID][DATA]...
```

但 PCAN-USB classic 协议中，**普通 CAN 帧记录在 ID 之后还有 2 字节时间戳（TIMESTAMP）**：

```
[0x02][count][SL][ID 2B/4B][TIMESTAMP 2B][DATA dlc B]...
```

当前代码直接：

```java
rawId >>>= 5;          // 读完 ID
int canId = rawId & 0x7FFFFFFF;
byte[] data = new byte[dlc];
for (int j = 0; j < dlc && pos < len; j++) data[j] = buf[pos++];
```

**没有跳过 timestamp 2 字节**。这意味着：
- 如果普通 CAN 帧到达，代码会把 `TIMESTAMP` 当作 CAN 数据读；
- 真正的 CAN 数据会被当作下一帧的 `SL` 或后续字段解析；
- 轻则数据错位，重则触发 `unknown prefix` / `truncated` 并丢弃整包。

但日志中没有出现 `truncated` 或 `unknown prefix`，说明这段时间内确实没有普通 CAN 帧到达，否则大概率会打印错误。

### 可能性 3：TX echo 过滤 / ID 过滤（概率 15%）

日志中没有 `TX echo skipped:` 或 `frame filtered out:`，因此当前这 15 秒内没有发生过滤拦截。但如果对端发送的帧碰巧与 `lastTxFrame` 同 ID/DLC/Data，会被 echo 过滤丢弃；或者被 `matchesFilter()` 过滤。不过日志中连帧都没进入，所以过滤不是当前主因。

---

## 四、当前代码仍存在的接收层问题

| 问题 | 代码位置 | 影响 | 优先级 |
|---|---|---|---|
| **普通 CAN 帧记录缺少 timestamp 解析** | `PCANUSB.java` `decodeFrames()` 第 520-545 行 | 普通 CAN 帧到达后会把 timestamp 当数据，真实数据错位，整包可能丢弃 | P0 |
| **`write()` 后仍 `drain(epMsgIn, 50)`** | `PCANUSB.java` 第 348 行 | 本端发送后 50ms 内到达的对端回复会被清空 | P1 |
| **TX echo 过滤只保留 `lastTxFrame` 一帧** | `PCANUSB.java` 第 547-584 行 | 连续发送时，对端回复与最近发送帧同 ID 会被误杀 | P1 |
| **标准帧 ID 掩码不严谨** | `PCANUSB.java` 第 537 行 | `rawId & 0x7FFFFFFF` 应改为 `& 0x7FF`（标准帧）或 `& 0x1FFFFFFF`（扩展帧） | P2 |
| **INTERNAL 帧仍被跳过（合理）** | `PCANUSB.java` 第 499-517 行 | 当前日志中 func=4/1 的 internal 帧跳过是正确的，但会丢失总线错误状态信息 | P2 |

---

## 五、验证下一步（不改代码）

打开 Logcat，过滤 `PCANUSB`，让对端做以下操作：

1. **连续发送 100 帧标准帧，ID=0x123，DLC=4，数据=01 02 03 04**。  
   观察日志中是否出现 `SL=0x04`（DLC=4 的标准帧）。  
   - 如果出现 → 说明普通 CAN 帧到达，但代码解析错误（timestamp 没处理）。  
   - 如果不出现 → 说明对端帧根本没到达 PCAN-USB 的 USB 层，重点查总线/硬件/终端电阻。

2. **让对端发送一帧扩展帧，ID=0x18FF1234，DLC=8**。  
   观察日志是否出现 `SL=0x28`（DLC=8 扩展帧）。

3. **在本端不发送任何帧的情况下**，只看对端发送。  
   排除 `drain(epMsgIn, 50)` 和 TX echo 过滤的干扰。

4. 如果步骤 1 中出现 `truncated at ID` 或 `unknown prefix` 日志，几乎可以确认是 **timestamp 字段没解析** 导致数据错位。

---

## 六、核心结论

1. **日志证明 USB 链路正常**：设备打开成功、端点正确、BUS-ON 成功、固件 internal 帧能周期性收到。  
2. **当前日志中没有普通 CAN 数据帧**：所有 EP2 数据都是 `0x42`（timestamp 同步）和 `0x40`（error/status）的 internal 帧，被代码正确跳过。  
3. **因此 UI 不显示 RX 数据**：因为 `pcan.read()` 根本没有解码出普通 CAN 帧，不是过滤或 UI 问题。  
4. **最可能根因**：对端发送的普通 CAN 帧没有到达 PCAN-USB 的 USB 接收层；或者到达后被当前代码缺少 timestamp 解析的逻辑错误地丢弃/错位。  
5. **建议先验证第一步**：让对端持续发送标准帧，看日志是否出现 `SL=0x04` 之类的普通 CAN 帧 SL。这能一次性判断是"硬件/总线没到"还是"代码解析错"。
