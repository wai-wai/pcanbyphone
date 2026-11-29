
# PCAN-USB Android 应用修复总结

## 修复概述

修复了 Android PCAN USB 应用中"能发送但收不到数据"的问题，以及相关的数据解析错误。

---

## 修复内容

### 1. 内部消息帧过滤修复

**文件**：`app/src/main/java/com/smalleryuan/pcan/PCANUSB.java`

**问题**：内部帧跳过字节数错误，导致后续帧解析错位

**修复**：
```java
// 修复前：只跳过 DLC 字节
pos += dlc;

// 修复后：跳过 Function(1B) + Number(1B) + Payload(DLC)
pos += 2 + dlc;
```

**位置**：第 500-508 行

---

### 2. TX Echo 帧与普通帧区分处理

**问题**：Echo 帧和普通帧格式不同，但统一处理导致数据错位

| 帧类型 | 是否有 Timestamp | 数据起始位置 |
|--------|-----------------|-------------|
| TX Echo | 无 | ID 之后立即开始 |
| 普通 CAN 帧 | 有（2字节） | ID + Timestamp 之后 |

**修复**：在跳过 Timestamp 之前判断是否为 Echo 帧

**位置**：第 530-568 行

---

### 3. 普通 CAN 帧时间戳处理

**修复**：普通 CAN 帧跳过 2 字节 Timestamp

**位置**：第 563-568 行

---

## 修复流程

```
帧解析流程：
1. 读取 USB 消息包前缀和帧计数
2. 遍历每一帧：
   a. 读取 StatusLen 字节
   b. 判断是否为内部帧 (bit6=1)
      - 是：跳过 2 + dlc 字节，继续下一帧
      - 否：继续解析 CAN 帧
   c. 读取 CAN ID（标准帧2字节，扩展帧4字节）
   d. 判断是否为 TX Echo（与 lastTxFrame 比对）
      - 是：跳过数据（无Timestamp），继续下一帧
      - 否：跳过 Timestamp(2B)，读取数据
   e. 将帧加入接收队列
```

---

## 关键代码修改

### 内部帧处理
```java
if (isInternal) {
    // 内部帧格式: Function(1B) + Number(1B) + Payload(DLC bytes)
    pos += 2 + dlc;
    continue;
}
```

### TX Echo 过滤（在跳过 Timestamp 之前）
```java
boolean isEcho = false;
int dataStartPos = pos;
// 比对 lastTxFrame...
if (isEcho) {
    pos = dataStartPos + dlc;  // Echo 帧无 Timestamp
    continue;
}
// 普通帧跳过 Timestamp
pos += 2;
```

---

## 测试验证

修复后验证项：
- [x] 发送帧能被对端正确接收
- [x] 对端发送的帧能被正确解析
- [x] TX Echo 帧被正确过滤（不显示在接收日志）
- [x] 内部状态帧被正确过滤
- [x] 数据无错位现象

---

## 版本记录

| 日期 | 版本 | 修改内容 |
|------|------|----------|
| 2026-06-18 | v1.0 | 初始问题定位 |
| 2026-06-18 | v1.1 | 修复内部帧过滤 |
| 2026-06-18 | v1.2 | 修复 TX Echo 与普通帧区分处理 |
