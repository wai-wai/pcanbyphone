# PCAN-USB 通信协议与 TX Echo 分析

> 基于 `peak-linux-driver-9.1.0/driver/src/pcan_usb.c` 和 `PCAN-Basic_Linux-5.0.0.1116/libpcanbasic/pcanbasic/src/pcbcore.c` 源码整理。
>
> 目的：为当前 Android 项目（`PCANUSB.java`）的回显过滤提供官方协议依据。

---

## 一、目录来源

| 目录 | 内容 |
|------|------|
| `D:\work\pcan\peak-linux-driver-9.1.0` | PEAK 官方 Linux 内核驱动源码，包含 `pcan_usb.c` 等最权威的 PCAN-USB 协议实现。 |
| `D:\work\pcan\PCAN-Basic_Linux-5.0.0.1116` | PEAK 官方 PCAN-Basic API（Linux 版）源码，展示用户层如何调用 echo 功能。 |

---

## 二、PCAN-USB 通信协议整理

### 2.1 USB 端点

PCAN-USB 使用 **USB Bulk Transfer**：

| 端点 | 地址 | 方向 | 用途 |
|------|------|------|------|
| EP1 | 0x01 | OUT | 命令通道（16 字节命令包） |
| EP1 | 0x81 | IN  | 命令通道返回 |
| EP2 | 0x02 | OUT | 消息通道（CAN 帧发送） |
| EP2 | 0x82 | IN  | 消息通道（CAN 帧/状态/回显接收） |

### 2.2 命令包格式（EP1 OUT，16 字节）

```c
typedef struct {
    u8  Function;
    u8  Number;
    u8  Param[14];
} __attribute__((packed)) PCAN_USB_PARAM;
```

常用命令：

| Function | Number | 含义 |
|----------|--------|------|
| 1 | 2 | 设置波特率（BTR0/BTR1） |
| 3 | 2 | 设置总线状态（0=BUS-OFF, 1=BUS-ON） |
| 9 | 1/2 | 读/写控制器寄存器 |

### 2.3 消息包格式（EP2 OUT/IN）

一条 USB 包 = 头部 + 若干帧：

```
[0] 0x02       = 格式码（PCAN_USB_FORMAT_CODE）
[1] n          = 本包中包含的 CAN 帧数量
[2..] n 个帧数据
```

### 2.4 单帧结构（SL 字节）

每帧以 **Status/Length（SL）** 字节开头：

| Bit | 名称 | 含义 |
|-----|------|------|
| 7 | `STLN_WITH_TIMESTAMP` | 仅 INTERNAL 状态帧使用 |
| 6 | `STLN_INTERNAL_DATA` | 1=INTERNAL 状态帧，0=普通 CAN 帧 |
| 5 | `STLN_EXTENDED_ID` | 1=扩展帧（29位 ID） |
| 4 | `STLN_RTR` | 1=RTR 帧 |
| 3-0 | `STLN_DATA_LENGTH` | DLC（0-8） |

### 2.5 发送帧编码（EP2 OUT）

官方驱动 `pcan_usb_encode_msgs()` 编码：

```
SL | ID (2B/4B LE) | DATA (DLC bytes) | [可选: ECHO_ID byte]
```

关键位编码：

- **标准帧**：`id << 5 | 0x01`（SRR 标志）
- **扩展帧**：`id << 3 | 0x01`（SRR 标志）
- **Single-Shot**：再或上 `0x02`（AT 标志）
- **RTR**：SL 中 `STLN_RTR` 置位，无 DATA 段

> **SRR 标志（ID 最低位为 1）** 的含义：告诉固件“成功发送后请把本帧复制回接收路径”。这是产生 TX Echo 的根本原因。

### 2.6 接收帧解码（EP2 IN）

官方驱动 `pcan_usb_decode_msgs()` 解码：

```
SL | ID (2B/4B LE) | TIMESTAMP (2B LE) | DATA (DLC bytes) | [可选: ECHO_ID byte]
```

重要步骤：

1. 读 `SL` 字节，判断 INTERNAL / 普通 CAN 帧
2. 普通 CAN 帧读取 ID，并检查 ID 第一个字节 LSB 是否为 1 → 设置 `PCANFD_MSG_SLF`（自发自收）
3. 读 2 字节 TIMESTAMP（第一帧为 16 位，后续帧为 8 位差值）
4. 读 DLC 字节数据
5. 如果 `PCANFD_MSG_SLF` 置位，再读一个字节：
   - 若该字节最高位为 1（`PCAN_USB_ECHO_ID = 0x80`），则标记为 `PCANFD_MSG_ECHO`
   - 低 7 位为 `client_id`（应用层回显标识）

### 2.7 时间戳（TIMESTAMP）

- 固件内部以 **42.667 µs/tick** 计数
- 时间戳同步：固件每约 1 秒发送一次 INTERNAL 时间戳同步帧（`SL=0x42`，Function=0x04）
- 驱动根据同步帧校准后续 tick 到真实时间
- 接收帧的 TIMESTAMP 是**相对固件上电后的 tick 数**，不是绝对时间

---

## 三、官方 TX Echo 机制

### 3.1 发送路径如何请求回显

在 Linux 驱动中，当 `tx.msg.flags` 包含 `PCANFD_MSG_ECHO` 或 `PCANFD_MSG_SLF` 时：

1. 发送帧 ID 的 LSB 置 1（SRR 标志）
2. 如果 `PCANFD_MSG_ECHO` 还请求了，帧末尾追加 1 字节：`PCAN_USB_ECHO_ID (0x80) | client_id`

### 3.2 接收路径如何识别回显

```c
if (rx.msg.flags & PCANFD_MSG_SLF) {
    u8 tmp = *ucMsgPtr++;
    if (tmp & PCAN_USB_ECHO_ID) {
        rx.msg.flags |= PCANFD_MSG_ECHO;
        rx.msg.ctrlr_data[PCANFD_ECHOID] = tmp & ~PCAN_USB_ECHO_ID;
    }
}
```

### 3.3 官方标志位定义

```c
#define PCANFD_MSG_SLF   0x00000004  // 自发自收（self-reception）
#define PCANFD_MSG_ECHO  0x00000010  // 应用层请求的回显
```

- `SLF` 表示这是硬件自发自收的帧（可能是自己发送的帧被总线返回）
- `ECHO` 表示这是应用层明确请求的回显帧，带 `client_id`

### 3.4 PCANBasic 的默认行为

在 `PCAN-Basic_Linux-5.0.0.1116/libpcanbasic/pcanbasic/src/pcbcore.c`：

```c
#define DEFAULT_PARAM_ECHO_STATUS  PCAN_PARAMETER_OFF
```

**结论：PCANBasic API 默认不请求硬件回显。** 因此使用 PCANBasic 时通常不会收到 TX Echo。

> 注：用户可以通过 `PCAN_PARAMETER_ECHO_STATUS` 参数开启，但默认关闭。

---

## 四、回显帧 vs 实际 RX 帧的协议区别

### 4.1 协议格式上

**回显帧和真实 RX 帧的格式完全相同**，都走 EP2 IN，结构都是：

```
SL | ID | TIMESTAMP | DATA | [ECHO_ID byte]
```

### 4.2 语义内容上

| 特征 | 回显帧（TX Echo） | 真实 RX 帧 |
|------|-------------------|------------|
| 来源 | 固件把发送帧复制回接收路径 | CAN 总线上其他节点发送 |
| 触发条件 | 发送帧 ID 的 SRR 位为 1 | 总线活动 |
| 末尾字节 | 若请求 ECHO，则为 `0x80\|client_id` | 无 ECHO_ID 字节 |
| SLF 标志 | 通常为 1（自发自收） | 通常为 0 |
| TIMESTAMP | 可能为 0（发送瞬间） | 通常非 0 |
| 内容 | 与发送帧 ID/DLC/DATA 完全相同 | 与发送帧无关 |
| 是否应显示 | 不应显示 | 应显示 |

### 4.3 关键区别总结

**纯协议层无法区分**。必须依赖以下一个或多个语义信息：

1. **官方 ECHO_ID 字节**：发送时带 `0x80\|client_id`，接收时识别该字节确认是回显
2. **SLF 标志**：ID 第一个字节 LSB 为 1，表示自发自收
3. **TIMESTAMP 启发式**：回显通常 TIMESTAMP=0，但不可靠
4. **应用层历史匹配**：比对发送历史，ID/DLC/DATA 完全相同则判定为回显

---

## 五、当前 Android 代码与官方实现的差异

### 5.1 当前 Android `PCANUSB.java` 的做法

1. 发送时**总是**设置 SRR 位（`rawId |= 0x01`）→ 这会让固件**总是回传**
2. 发送时**没有**追加 `PCAN_USB_ECHO_ID` 字节
3. 接收时：
   - 跳过 TIMESTAMP（2 字节）
   - 如果 `TIMESTAMP == 0`，进入 txHistory 匹配
   - 若 ID/EXT/RTR/DLC/DATA 与发送历史一致，则判定为回显并过滤

### 5.2 与官方驱动的差异

| 项目 | 官方 Linux 驱动 | 当前 Android 代码 |
|------|-----------------|-------------------|
| 发送是否请求 SRR | 仅在 `PCANFD_MSG_SLF/ECHO` 时 | 总是设置 |
| 发送是否追加 ECHO_ID | 是（当 `PCANFD_MSG_ECHO`） | 否 |
| 接收是否识别 SLF | 是（ID LSB 位） | 否（但 ID 解码后 LSB 被右移消掉了） |
| 接收是否识别 ECHO_ID | 是 | 否 |
| 过滤方式 | 官方标志位 | `TIMESTAMP==0` + `txHistory` 匹配 |

### 5.3 当前方案的风险

| 风险 | 说明 |
|------|------|
| 总是请求 SRR | 固件必然回传，增加了不必要的过滤负担 |
| 依赖 `TIMESTAMP==0` | 若固件/总线条件下真实 RX 帧 TIMESTAMP=0，可能误过滤 |
| 没有 ECHO_ID 机制 | 无法兼容官方 PCANBasic 的 echo 语义 |
| txHistory 匹配 | 内容相同即过滤，但无法区分“自己发送的 echo”和“对端恰好发了相同内容” |

---

## 六、改进建议

### 方案 A：最简方案——发送时不请求 SRR

既然当前 UI 不需要显示回显，发送时**不要设置 SRR 位**（去掉 `rawId |= 0x01`），固件就不会回传 TX Echo，无需过滤。

**优点**：
- 彻底消除回显问题
- 代码最简单
- 与 PCANBasic 默认行为一致（PCANBasic 默认 echo_status=OFF）

**缺点**：
- 无法确认自己发送的帧是否成功上总线
- 丢失 self-reception 调试能力

### 方案 B：官方方案——实现完整 ECHO 机制

如果需要回显（比如确认发送成功），按官方协议实现：

1. 发送时追加 `PCAN_USB_ECHO_ID (0x80) | client_id` 字节
2. 接收时识别 SLF 标志和 ECHO_ID 字节
3. 将 `isEcho` 标志传给上层
4. UI 可根据 `isEcho` 决定是否显示

**优点**：
- 与官方驱动行为一致
- 可区分“回显”和“真实 RX”
- 不依赖 TIMESTAMP 启发式

**缺点**：
- 改动量较大，需要调整 `CANFrame` 和发送/接收包格式
- 需要确认固件是否支持 ECHO_ID（较新固件支持）

### 方案 C：折中方案——保留当前 txHistory 但加 SLF 识别

在现有 `txHistory` 机制基础上，增加对 SLF 标志的识别：

1. 发送时保持 SRR 位（请求回传）
2. 接收时检查 ID 第一个字节 LSB 是否为 1 → 设置 `isSlf`
3. 只有 `isSlf` 为 true 的帧才进入 txHistory 匹配
4. 不依赖 `TIMESTAMP==0`

**优点**：
- 兼容现有架构
- 比纯 TIMESTAMP 方法更可靠

**缺点**：
- 仍无法区分“对端恰好发了相同内容”
- 仍没有官方 ECHO_ID 机制

---

## 七、结论

1. **PCAN-USB 协议在格式上不把回显帧和真实 RX 帧区分开**；区别在语义层。
2. **官方 Linux 驱动通过 `PCAN_USB_ECHO_ID` 字节和 `PCANFD_MSG_ECHO/SLF` 标志来识别回显**。
3. **PCANBasic 默认关闭 echo**，因此使用 PCANBasic 的 Windows/Linux 程序通常不会遇到回显显示问题。
4. **当前 Android 代码总是设置 SRR 位导致固件回传，却又没有实现官方 ECHO 识别，只能用 `TIMESTAMP==0 + txHistory` 做启发式过滤**，这不够稳健。
5. **推荐方案**：如果不需要回显，直接去掉发送时的 SRR 位；如果需要回显，按官方协议实现 ECHO_ID 机制。
