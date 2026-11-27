
# PCAN-USB Classic 协议规范

## 1. StatusLen (SL) 字节位定义

```
Bit 7: STLN_WITH_TIMESTAMP = 0x80 - 时间戳标志（内部消息使用）
Bit 6: STLN_INTERNAL_DATA  = 0x40 - 内部消息标志
Bit 5: STLN_EXTENDED_ID    = 0x20 - 扩展帧标志
Bit 4: STLN_RTR            = 0x10 - RTR 帧标志
Bit 0-3: STLN_DATA_LENGTH  = 0x0F - DLC (数据长度码)
```

**判断规则**：
- `bit6 == 1` → 内部消息帧
- `bit6 == 0` → 真实 CAN 数据帧

---

## 2. USB 端点定义

| 端点 | 方向 | 用途 |
|------|------|------|
| EP1 OUT (0x01) | 主机→设备 | 命令通道 |
| EP1 IN (0x81) | 设备→主机 | 命令响应 |
| EP2 OUT (0x02) | 主机→设备 | 消息通道（发送 CAN 帧） |
| EP2 IN (0x82) | 设备→主机 | 消息通道（接收 CAN 帧） |

---

## 3. 帧格式

### 3.1 USB 消息包结构

```
[0] Prefix (MSG_FMT_CODE = 0x02)
[1] Frame Count
[2...] Frame Data (重复 Count 次)
```

### 3.2 内部消息帧格式 (bit6=1)

```
[0] StatusLen (bit6=1)
[1] Function
[2] Number
[3...] Payload (DLC bytes)
```

**Function 常见值**：
- 0x01: 错误计数
- 0x02: 模拟输入
- 0x03: 总线负载
- 0x04: 时间戳同步

### 3.3 CAN 数据帧格式 (bit6=0)

**标准帧 (bit5=0)**：
```
[0] StatusLen (bit6=0, bit5=0)
[1-2] CAN ID (LE, 包含 SRR 位)
[3-4] Timestamp (LE) - 仅普通CAN帧有
[5...] Data (DLC bytes)
```

**扩展帧 (bit5=1)**：
```
[0] StatusLen (bit6=0, bit5=1)
[1-4] CAN ID (LE, 包含 SRR 位)
[5-6] Timestamp (LE) - 仅普通CAN帧有
[7...] Data (DLC bytes)
```

### 3.4 TX Echo 帧格式（固件回显）

```
[0] StatusLen (bit6=0)
[1-2/4] CAN ID (LE)
[2/4+1...] Data (DLC bytes) - 无 Timestamp！
```

**关键区别**：TX echo 帧**没有**2字节时间戳，直接是 ID 后跟数据。

---

## 4. CAN ID 编码

### 发送时编码

```java
int rawId = f.id;
if (f.isExtended) { 
    rawId = (rawId << 3) | 0x01;  // 左移3位 + SRR=1
} else { 
    rawId = (rawId << 5) | 0x01;  // 左移5位 + SRR=1
}
// 按小端序写入字节
```

### 接收时解码

```java
int rawId = ...; // 从字节流读取
if (isExtended) {
    rawId >>>= 3;
} else {
    rawId >>>= 5;
}
int canId = rawId & 0x7FFFFFFF;
```

---

## 5. 命令格式

命令通过 EP1 OUT 发送，格式：

```
[0] Function
[1] Number
[2-5] Parameters (P0-P3)
```

**常用命令**：

| Function | Number | 说明 |
|----------|--------|------|
| 0x01 | 0x00 | BUS OFF |
| 0x01 | 0x01 | BUS ON |
| 0x03 | 0x00 | SET BITRATE (P0=BTR0, P1=BTR1) |

---

## 6. 波特率 BTR0/BTR1 对照表

| 波特率 | BTR0 | BTR1 |
|--------|------|------|
| 1 Mbps | 0x00 | 0x14 |
| 500 kbps | 0x00 | 0x1C |
| 250 kbps | 0x01 | 0x1C |
| 125 kbps | 0x03 | 0x1C |
| 100 kbps | 0x04 | 0x1C |
| 50 kbps | 0x09 | 0x1C |
| 20 kbps | 0x13 | 0x1C |
| 10 kbps | 0x27 | 0x1C |

---

## 7. 关键实现要点

### 7.1 帧解析流程

```
1. 读取 USB 消息包前缀和帧计数
2. 遍历每一帧：
   a. 读取 StatusLen 字节
   b. 判断是否为内部帧 (bit6=1)
      - 是：跳过 Function(1B) + Number(1B) + Payload(DLC)
      - 否：继续解析 CAN 帧
   c. 读取 CAN ID（标准帧2字节，扩展帧4字节）
   d. 判断是否为 TX Echo（与 lastTxFrame 比对）
      - 是：跳过数据（无Timestamp），继续下一帧
      - 否：跳过 Timestamp(2B)，读取数据
   e. 将帧加入接收队列
```

### 7.2 TX Echo 过滤

**关键**：Echo 帧和普通帧的处理不同：

| 帧类型 | 是否有 Timestamp | 数据起始位置 |
|--------|-----------------|-------------|
| TX Echo | 无 | ID 之后立即开始 |
| 普通 CAN 帧 | 有（2字节） | ID + Timestamp 之后 |

**处理逻辑**：
```java
// 在跳过 Timestamp 之前判断是否为 Echo
if (isEcho) {
    pos = dataStartPos + dlc;  // 跳过数据（无 Timestamp）
    continue;
}
// 普通帧：跳过 Timestamp
pos += 2;
```

---

## 8. 常见问题与解决方案

### 8.1 数据错位（偏移1-2字节）
**现象**：接收数据与发送数据偏移
**原因**：Echo 帧和普通帧的 Timestamp 处理不一致
**修复**：在跳过 Timestamp 之前判断并过滤 Echo 帧

### 8.2 内部帧未正确过滤
**现象**：出现很多不认识的帧 ID（如 0x0000028xx）
**原因**：内部帧跳过字节数错误
**修复**：内部帧需跳过 `2 + dlc` 字节（Function + Number + Payload）

### 8.3 发送后收不到数据
**现象**：能发送但收不到响应
**原因**：可能是 write() 后 drain() 清空了端点
**修复**：检查 drain 时机，或使用 Echo 过滤替代 drain

---

## 9. 参考资料

- PEAK Linux Driver: `pcan_usb.c`
- PCAN-USB Classic 官方文档

---

## 10. 版本记录

| 日期 | 版本 | 修改内容 |
|------|------|----------|
| 2026-06-18 | v1.0 | 初始版本，整理协议规范 |
| 2026-06-18 | v1.1 | 添加 TX Echo 帧格式说明 |
| 2026-06-18 | v1.2 | 添加关键实现要点和常见问题 |
