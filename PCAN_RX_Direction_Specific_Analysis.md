# PCAN Android 项目：对端能收到、本端能发送但收不到 — 深度根因分析

**分析背景**：用户已确认 **另一端 CAN 工具能正常收到本端发送的数据**，即：
- CAN 总线物理层正常；
- 本端 PCAN-USB 发送通道正常；
- 对端设备确实在总线上发送了数据；
- 本端 Android 程序却显示“接收不到数据”。

**约束**：只分析、不修改代码。

在此背景下，问题范围被极大地缩小到**本端 PCAN-USB 的接收路径**（从 USB IN 端点读取 → 解码 → 过滤 → UI 显示）。本报告针对这一场景做深度定位。

---

## 1. 结论速览

既然“对端能收到本端发送”，说明：
- **波特率一致**（否则对端无法解码本端帧）；
- **USB 连接、权限、OUT 端点正常**；
- **CAN 总线没有断路/终端电阻问题**；
- **PCAN-USB 硬件本身能参与总线通信**。

因此本端“收不到”几乎可以确定是**本端接收路径的解析/过滤问题**，而不是硬件或总线问题。

按可能性从高到低排列：

| 概率 | 根因 | 关键证据/代码位置 |
|------|------|-------------------|
| **60%** | **接收解码格式错误：假设了本不该存在的 2 字节 TIMESTAMP** | `PCANUSB.java` 第 535-540 行，在 ID 与数据之间强制跳过 2 字节；如果 PCAN-USB classic 固件实际格式为 `SL | ID | DATA`，则 DLC ≤ 2 的帧会完全无法解码，DLC > 2 的帧数据错位。 |
| **20%** | **`write()` 后 `drain(epMsgIn, 50)` 把对端回复直接清空** | `PCANUSB.java` 第 349 行；如果对端在本端发送后 50ms 内回复，回复会被 drain。 |
| **10%** | **TX echo 过滤把真实 RX 当回显丢弃** | `PCANUSB.java` 第 550-585 行；`lastTxFrame` 只保留一帧，请求-响应同帧场景被误杀。 |
| **5%** | **INTERNAL 标志帧被跳过** | `PCANUSB.java` 第 500-513 行；若固件把真实 CAN 帧标记为 INTERNAL，则全部丢弃。 |
| **5%** | **接收端点回退到 EP1 IN，读到命令响应而非 CAN 帧** | `PCANUSB.java` 第 243、251 行；找不到 0x82 时回退到 0x81。 |

下面详细展开每一项。

---

## 2. 最高概率根因：接收解码格式错误（2 字节 TIMESTAMP 假设）

### 2.1 当前代码的接收格式假设

`PCANUSB.decodeFrames()` 中，对普通 CAN 帧的解析顺序是：

```
SL(1B) | ID(2B/4B LE) | TIMESTAMP(2B) | DATA(dlc B)
```

对应代码（第 516-548 行）：

```java
// 读取 CAN ID (LE)
if (isExt) { rawId >>>= 3; } else { rawId >>>= 5; }
int canId = rawId & 0x7FFFFFFF;

// 跳过 2 字节 TIMESTAMP
if (pos + 2 > len) { Log.w(TAG, "truncated at TIMESTAMP"); break; }
pos += 2;

// 读取 DLC 字节的真实 CAN 数据
byte[] data = new byte[dlc];
if (!isRtr) {
    for (int j = 0; j < dlc && pos < len; j++) {
        data[j] = buf[pos++];
    }
}
```

代码明确假设：**PCAN-USB 固件在 ID 与数据之间插入了 2 字节时间戳**。

### 2.2 PCAN-USB classic 的实际格式

PCAN-USB classic（以及 PEAK Linux driver `pcan_usb.c` 中的旧版协议）的接收格式是：

```
SL(1B) | ID(2B/4B LE) | DATA(dlc B)
```

**普通 CAN 帧并没有 2 字节 TIMESTAMP**。时间戳是通过独立的 **INTERNAL 消息**（StatusLen bit6=1）单独发送的，例如每包结束后或定时发送的时间戳信息。

> 注意：PCAN-USB Pro / FD 等新型号可能使用带时间戳的格式，但当前项目 `PCANUSB.java` 的注释和代码（`PRODUCT_USB = 0x000C`）指向的是 **PCAN-USB classic**。

### 2.3 当假设错误时会发生什么

假设 PCAN-USB classic 实际返回的是 `SL | ID | DATA`，用一个具体例子说明：

**真实 USB 数据**（标准帧，ID=0x100，DLC=2，DATA=[0x11, 0x22]）：

```
02 01 02 01 20 11 22
│  │  │  │  │  │  │
│  │  │  │  │  │  └── data[1]
│  │  │  │  │  └──── data[0]
│  │  │  │  └─────── rawId high
│  │  │  └────────── rawId low
│  │  └───────────── SL (DLC=2)
│  └──────────────── count=1
└─────────────────── prefix=0x02
```

**代码解析过程**：
1. `prefix = 0x02`，`count = 1` ✓
2. `SL = 0x02` → `dlc = 2`，`isExt = false`，`isRtr = false`，`isInternal = false` ✓
3. 读 ID：rawId = 0x2001，STD 帧 `>>> 5` → `canId = 0x100` ✓
4. **跳过 2 字节 TIMESTAMP**：`pos` 从 5 跳到 7
5. **读 DLC 字节数据**：`pos + 2 > len`（7 + 2 > 7），触发 `break`！
6. 该帧**没有加入 `rxQueue`**，`decodeFrames` 返回 0。

结果就是：**读到了原始字节，但无法解码成任何帧**，`read()` 返回 -1，界面上永远看不到 RX 数据。

### 2.4 为什么本端“能发送”

发送路径 `buildTxPacket()` 的格式是：

```
0x02 | count | SL | ID | DATA
```

没有 TIMESTAMP，也没有 Native 层强加的 EchoID 字节。这个格式与 PCAN-USB classic 实际发送协议一致，所以**发送能成功**，对端能收到。

**接收和发送的格式假设不一致**：发送格式正确（无 timestamp），接收格式错误（强行跳过 2 字节 timestamp），完美解释了“能发送但收不到”的现象。

### 2.5 不同 DLC 下的表现差异

| DLC | 实际包长（STD，无 TS） | 代码解析结果 |
|-----|------------------------|--------------|
| 0 | 5 字节 | 跳过 2 字节后 pos=7 > len=5，break，无帧解码。 |
| 1 | 6 字节 | 跳过 2 字节后 pos=7 > len=6，break，无帧解码。 |
| 2 | 7 字节 | 跳过 2 字节后 pos=7，pos+2 > len=7，break，无帧解码。 |
| 3 | 8 字节 | 跳过 2 字节后读 3 字节 data，但只读到 1 字节（pos 越界），解码出错误 DLC=3 但 data 只有 1 字节。 |
| 8 | 13 字节 | 跳过 2 字节后读 8 字节 data，实际从 data[2] 开始读到末尾，丢失前 2 字节。 |

**结论**：如果测试时使用的是短数据帧（DLC=0~2），界面上会完全“收不到”；如果使用的是长数据帧，会收到但数据错误，且后续帧会错位解析。

### 2.6 如何验证

打开 Logcat，过滤 `PCANUSB`，观察 `USB RX EP2:` 原始字节。例如：

- 如果对端发送 `ID=0x123, DLC=2, DATA=[0xAA, 0xBB]`，实际 USB 数据应该是：
  ```
  02 01 02 25 01 AA BB
  ```
  （标准帧 ID=0x123 编码为 rawId = 0x123 << 5 | 1 = 0x2461，LE 存储为 0x61, 0x24）
  如果 Logcat 显示长度是 7 字节且没有 2 字节时间戳，即可确认当前代码假设错误。

- 如果代码假设正确，实际 USB 数据应该是：
  ```
  02 01 02 25 01 XX YY AA BB
  ```
  长度 9 字节，中间多 2 字节 timestamp。

### 2.7 修复建议（不改代码，只记录）

若验证确认没有 timestamp，应修改 `PCANUSB.decodeFrames()`：
1. 删除 `pos += 2` 的 timestamp 跳过逻辑；
2. 直接 `data = buf[pos ... pos+dlc]`；
3. 同步修正 `pcan_protocol.cpp` 中的 `decodeFrame`，因为 Native 层也做了同样的错误假设（虽然当前未被调用）。

---

## 3. 次高概率根因：`write()` 后 `drain()` 清空回复

### 3.1 代码位置

```java
public int write(CANFrame frame) {
    ...
    int w = conn.bulkTransfer(epMsgOut, pkt, pkt.length, 1000);
    if (w < 0) { ... return -1; }

    synchronized (echoLock) {
        lastTxFrame = frame.copy();
    }

    // 清空消息 IN 端点中的回显帧，避免干扰后续真实 RX 帧的接收。
    drain(epMsgIn, 50);   // <-- PCANUSB.java 第 349 行
    return 0;
}
```

### 3.2 影响

`drain(epMsgIn, 50)` 会清空 EP2 IN 端点中**已到达但未读取**的 64 字节包。如果另一端在本端发送后 **50ms 内回复**，该回复会被直接丢弃。

### 3.3 场景

- 用户发送一帧请求；
- 对端收到后 10ms 内回复；
- 回复帧到达 PCAN-USB 的 EP2 IN 缓冲区；
- `drain(epMsgIn, 50)` 把这帧回复清空；
- 用户界面上永远看不到回复。

**注意**：如果另一端是“主动、独立、周期性发送”（不是回复本端请求），则 `drain` 不会每次都清掉它，除非本端在频繁发送。但如果本端发送一次，对端立即回复一次，那么 50ms 的 drain 时间窗口足以清空大多数快速回复。

### 3.4 为什么还会“偶尔收到”

如果总线延迟或软件调度导致回复在 50ms 之后才到达 EP2 IN 缓冲区，就能躲过 drain。但多数情况下回复会很快，所以用户几乎看不到 RX。

### 3.5 修复建议（记录）

1. **删除 `write()` 中的 `drain(epMsgIn, 50)`**：改为在软件层做 TX echo 过滤，而不是硬件层清空缓冲区；
2. 如果必须清空，只清空**一次**（一个 64 字节包），而不是用 50ms 超时反复 drain；
3. 或者使用更精确的回显过滤：比较时间戳、使用 FIFO 记录最近 N 帧发送。

---

## 4. 中概率根因：TX echo 过滤误杀真实 RX

### 4.1 代码位置

`PCANUSB.java` 第 550-585 行。

### 4.2 问题

`lastTxFrame` 只保存最近一帧发送，接收时比较：
- ID 相同；
- 是否扩展相同；
- 是否 RTR 相同；
- DLC 相同；
- Data 逐字节相同。

如果全部匹配，就当作回显丢弃。

### 4.3 与当前场景的关联

如果另一端回复的帧与请求帧 **同 ID 且同 DATA**（例如某些心跳、状态同步、UDS 肯定响应），则会被过滤。

但在“对端能收到、本端收不到”的场景下，如果发送与接收的数据内容不同，则不是这个原因。

### 4.4 如何验证

观察 Logcat 是否有 `TX echo skipped:` 日志。如果有，说明该帧被过滤。

---

## 5. 低概率根因：INTERNAL 帧被跳过

### 4.1 代码位置

`PCANUSB.java` 第 500-513 行。

### 4.2 问题

如果固件把真实 CAN 帧的 `StatusLen` 的 bit6 置为 1（标记为 INTERNAL），代码会：
- 读取 func/num；
- 跳过 dlc 字节；
- `continue` 丢弃。

### 4.3 与当前场景的关联

若 PCAN-USB 固件版本特殊，把所有 CAN 帧都标为 INTERNAL，则本端完全收不到。但另一端能收到说明 CAN 总线帧格式正常，固件是否标 INTERNAL 需要看 Logcat 中的 `INTERNAL frame:` 日志密度。

---

## 6. 低概率根因：接收端点回退到 EP1 IN

### 6.1 代码位置

`PCANUSB.java` 第 243、251 行。

### 6.2 问题

```java
epMsgIn = findEp(usbIface, EP_MSG_IN, 2);  // 0x82
if (epMsgIn == null) epMsgIn = epCmdIn;    // 回退到 0x81
```

如果设备没有 0x82 IN 端点，代码会回退到命令端点 0x81。EP1 IN 返回的是 16 字节命令响应，格式为：

```
Function(1B) | Number(1B) | Param[14]
```

而不是 CAN 帧包。`decodeFrames` 看到 `prefix != 0x02` 会丢弃，所以根本收不到 CAN 帧。

### 6.3 如何验证

查看 Logcat 中 `open()` 阶段的端点列表：

```
ep0: 0x02 OUT maxPkt=64
ep1: 0x81 IN  maxPkt=64
ep2: 0x02 OUT maxPkt=64
ep3: 0x82 IN  maxPkt=64
msg: IN=0x82
```

如果 `msg: IN=0x81`，说明回退发生了。

---

## 7. 已经排除的原因

基于“对端能收到本端发送”这一事实，以下原因可以基本排除：

| 原因 | 排除理由 |
|------|----------|
| 波特率不匹配 | 对端能正确解码本端帧，说明波特率一致。 |
| USB 连接/权限问题 | 本端能发送，说明 USB 连接和权限正常。 |
| 总线断路/终端电阻 | 对端能收到，说明总线物理层正常。 |
| PCAN-USB 硬件损坏 | 能发送，说明硬件 USB 和 CAN 发送通道正常。 |
| 另一端没有发送 | 用户已确认另一端在发送。 |

---

## 8. 综合判断与排查建议

### 8.1 最可能的情况

在当前代码下，**“对端能收到、本端能发送但收不到”** 的最可能组合是：

1. **主因**：`decodeFrames()` 错误地假设接收帧包含 2 字节 TIMESTAMP，导致 DLC 较小的帧完全无法解码。如果测试数据是短帧（DLC=0~2），界面上会完全空白。
2. **辅因**：`write()` 末尾的 `drain(epMsgIn, 50)` 会清空发送后 50ms 内到达的回复，进一步减少了能看到的 RX 帧数量。
3. **若发送和回复帧内容相同**：TX echo 过滤会进一步把回复丢弃。

### 8.2 建议的验证步骤（不改代码）

1. **打开 Logcat，过滤 `PCANUSB`**，观察以下三类日志：
   - `USB RX EP2: len=... data=...` — 确认 USB 层是否读到原始字节；
   - `decoded: id=... dlc=... data=...` — 确认是否解码成功；
   - `truncated at TIMESTAMP` — 如果出现，几乎可以确认“timestamp 假设错误”。

2. **查看 `open()` 阶段的端点日志**：确认 `msg: IN=0x82`，不是 `0x81`。

3. **让对端发送不同 ID 和数据**（与之前发送的帧不同），观察：
   - 如果还是收不到 → 主要是格式解析问题；
   - 如果能收到 → 说明是 TX echo 过滤或 drain 清空问题。

4. **让对端发送 DLC=8 的长数据帧**：
   - 如果收到但数据错位（前 2 字节丢失）→ 确认 timestamp 假设错误；
   - 如果完全收不到 → 可能是端点问题或 drain 问题。

5. **暂时停止本端发送**，只让对端发送：
   - 如果停止发送后就能收到 → 说明是 `write()` 中的 `drain` 或 TX echo 过滤问题；
   - 如果仍然收不到 → 说明是解析格式问题或端点问题。

6. **清空 ID 过滤**：点击“清除”按钮，确认不是过滤设置导致 UI 不显示。

---

## 9. 小结

- 对端能收到本端发送 → 问题锁定在本端接收路径，硬件和总线基本正常。
- 当前代码最可疑的 bug：**`decodeFrames()` 在 ID 与数据之间强制跳过 2 字节 TIMESTAMP**，而 PCAN-USB classic 的接收格式很可能没有这 2 字节。这会导致短帧（DLC ≤ 2）完全无法解码，长帧数据错位。
- 次要原因：`write()` 后 `drain(epMsgIn, 50)` 会清空对端快速回复；TX echo 过滤可能误杀请求-响应同帧。
- 验证方法：看 Logcat 中的 `USB RX EP2:` 原始字节长度和 `truncated at TIMESTAMP` 日志。

通过 Logcat 原始字节，可在不修改代码的情况下快速确认到底是哪一层丢数据。
