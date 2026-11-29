# PCAN 发送回显仍显示问题分析报告

> 状态：仅分析，不修改代码  
> 时间：2026-06-18  
> 基于文件：`app/src/main/java/com/smalleryuan/pcan/PCANUSB.java`（当前用户修改后的版本）

---

## 一、当前 TX Echo 过滤机制概述

当前代码在 `PCANUSB.java` 中实现了两条回显拦截线：

### 1. 发送后主动清空（`write()` 第 348 行）
```java
// 清空消息 IN 端点中的回显帧
// 某些固件版本需要在发送后立即清空回显，否则可能影响后续接收
drain(epMsgIn, 50);
```
发送完成后，会用一个 50ms 超时的 `bulkTransfer` 把 EP2 IN 端点里已经到达的数据全部读走并丢弃。

### 2. 接收时比较 `lastTxFrame`（`decodeFrames()` 第 530-565 行）
```java
boolean isEcho = false;
int dataStartPos = pos;
synchronized (echoLock) {
    if (lastTxFrame != null) {
        CANFrame tx = lastTxFrame;
        if (tx.id == canId
                && tx.isExtended == isExt
                && tx.isRtr == isRtr
                && tx.dlc == dlc) {
            if (dlc == 0) {
                isEcho = true;
            } else if (tx.data != null) {
                boolean dataMatch = true;
                for (int j = 0; j < dlc && j < tx.data.length && dataStartPos + j < len; j++) {
                    if (tx.data[j] != buf[dataStartPos + j]) {
                        dataMatch = false;
                        break;
                    }
                }
                isEcho = dataMatch;
            }
        }
    }
}
if (isEcho) {
    pos = dataStartPos + dlc;
    synchronized (echoLock) { lastTxFrame = null; }
    continue;
}
```

逻辑：在跳过普通 CAN 帧的 2 字节 TIMESTAMP 之前，先判断当前解析出的帧是否与上一次发送的帧“一模一样”。如果是，就跳过它，不放入 `rxQueue`。

---

## 二、为什么回显仍会显示？根因分析

即使两条拦截线都存在，仍有多个路径会让回显漏到 UI 上。

### 根因 1：假设“回显帧没有 TIMESTAMP”与固件实际行为不符（概率最高）

当前代码的关键假设写在注释里：
> “关键：回显帧没有TIMESTAMP，普通CAN帧有TIMESTAMP”

如果该假设不成立——即 PCAN-USB 固件返回的回显帧也是**标准 CAN 帧格式**（`SL | ID | TIMESTAMP | DATA`），那么第 546 行的比较位置就是错误的：

```java
for (int j = 0; j < dlc && j < tx.data.length && dataStartPos + j < len; j++) {
    if (tx.data[j] != buf[dataStartPos + j]) { ... }
}
```

此时 `dataStartPos` 指向的是 **TIMESTAMP 的第 1 字节**，而不是 CAN 数据。比较几乎必然失败，回显被误判为普通 RX 帧，然后继续跳过 2 字节 TIMESTAMP，再读后面的数据，显示在 UI 上。

**验证方法**：在 Logcat 中抓到一条疑似回显的 `USB RX EP2` 原始包，对比发送帧内容。如果看到：
- 与发送帧相同的 ID/DLC；
- 但数据区的某 2 字节与发送帧不相等；
- 而后面 dlc 字节又与发送帧相同；
即可确认该假设错误。

### 根因 2：`drain(epMsgIn, 50)` 只能清空 50ms 内到达的回显

```java
drain(epMsgIn, 50);
```

`drain` 的 `timeoutMs` 是 50。如果固件回显延迟超过 50ms（在某些总线繁忙或 USB 调度延迟场景下很常见），回显不会在这次 `drain` 中被清掉，而是留到下一次 `read()`，进入 `decodeFrames()` 的 echo 判断。

如果此时又因为根因 1 导致 echo 判断失败，回显就会显示。

**验证方法**：在 Logcat 里搜索 `USB RX EP2` 中是否出现与你发送帧相同 ID/DLC 的帧，且时间戳上距离 `write()` 超过 50ms。

### 根因 3：连续发送时，`lastTxFrame` 只保留最后一帧

```java
synchronized (echoLock) {
    lastTxFrame = frame.copy();
}
```

每次 `write()` 都会覆盖 `lastTxFrame`。如果用户连续发送多帧，或定时发送槽同时触发，只有最后一帧的回显有机会被匹配；前面帧的回显一旦延迟到达，就会因 `lastTxFrame` 已被覆盖而匹配失败，最终显示为 RX。

**验证方法**：
- 连续点击发送按钮，或开启多个定时发送槽；
- 观察 RX 列表中是否出现**与前面发送帧相同**、而非最后一帧的条目。

### 根因 4：回显帧的 `SL` 字节与发送帧不一致

发送时构造的 `SL` 字节：
```java
byte sl = (byte) (dlc & STLN_DLC_MASK);
if (f.isExtended) sl |= STLN_EXTENDED;
if (f.isRtr)      sl |= STLN_RTR;
```

但是某些 PCAN-USB 固件在回显时会把 `SL` 字节的 bit7（`STLN_WITH_TIMESTAMP`）置位，或保留某些状态位。如果回显的 `SL` 与发送时不同，则 `dlc` 或 `isExt` 或 `isRtr` 判断会不一致，echo 比较失败。

**验证方法**：对比发送帧与收到的疑似回显帧的 `SL` 字节（Logcat 中 `SL=0x...`）。如果不同，就是此原因。

### 根因 5：发送的帧与总线上真实 RX 帧内容完全相同

如果总线上存在另一个节点，或设备会回显并修改后再次发送，那么 UI 上显示的“回显”其实是**真实 RX 帧**，而不是 PCAN-USB 固件返回的发送回显。

判断标准：
- 拔掉本端 PCAN-USB，只让对端发送；
- 如果本端仍然显示该帧，说明它是真实 RX；
- 如果只有本端发送时才显示，说明它是固件回显。

### 根因 6：回显判断逻辑中“DLC=0 时直接判定为 echo”的副作用

```java
if (dlc == 0) {
    isEcho = true;
}
```

对于 DLC=0 的远程帧或空数据帧，代码直接认为是回显。这本身没问题，但会导致任何 DLC=0 的 RX 帧都被丢弃。如果用户同时看到“该显示的 RX 没显示”和“某些回显显示”，可能与此有关。不过这与“回显显示”现象关系较小，属于过滤过度问题。

### 根因 7：标准帧 ID 掩码不严谨，导致 lastTxFrame 与回显 ID 不匹配

```java
int canId = rawId & 0x7FFFFFFF;
```

标准帧只有 11 位有效 ID，应使用 `& 0x7FF`。扩展帧才用 `& 0x1FFFFFFF`。当前代码对所有帧都使用 31 位掩码。如果固件回显的标准帧 ID 编码中高位有差异（如右移后残留），则 `tx.id == canId` 可能失败，回显被显示。

不过该概率较低，因为 `rawId >>>= 5` 后高位已清零。

---

## 三、如何判断到底是哪个根因？（Logcat 验证步骤）

在 Android Studio 中过滤 `tag:PCANUSB`，然后执行一次发送并观察：

1. **先看 `write()` 附近是否打印了发送日志？**  
   当前代码没有打印 `write` 日志，建议临时加一条（仅调试）来确认发送时间。

2. **发送后 100ms 内是否出现 `USB RX EP2: len=... data=...`？**  
   - 如果 100ms 内出现，且 50ms 的 `drain` 没有清掉，说明回显延迟 > 50ms，或 `drain` 的 `timeoutMs` 实际过短。

3. **出现的疑似回显帧的 `SL` 字节是否与发送帧相同？**  
   - Logcat 中会打印 `SL=0x...: internal=... ext=... rtr=... dlc=...`。
   - 如果 `SL` 相同，进入下一步；如果不同，参考根因 4。

4. **疑似回显帧的 ID 是否与发送帧一致？**  
   - 如果 `decoded:` 日志出现，看 `id=0x...` 是否与发送帧一致。
   - 如果不一致，参考根因 7 或固件编码差异。

5. **数据区是否出现“先 2 字节不一致，后 dlc 字节一致”的模式？**  
   - 这是根因 1 的典型特征：回显帧也有 TIMESTAMP，代码在 timestamp 位置比较数据，失败；后面跳过 timestamp 后读到真实数据，显示为 RX。

6. **连续发送时，显示的“回显”是否只与最后一帧不一致？**  
   - 如果是，参考根因 3。

---

## 四、推荐修复方向（仅建议，不实施）

1. **确认 PCAN-USB 固件回显帧格式**  
   通过 Logcat 抓原始字节，确认回显帧是否包含 2 字节 TIMESTAMP。如果包含，则 echo 判断应放在跳过 TIMESTAMP 之后，或在比较数据时跳过 timestamp 偏移。

2. **移除或改进 `drain(epMsgIn, 50)`**  
   该 `drain` 会误伤真实 RX 回复。建议改为不主动清空，而完全依赖 `decodeFrames()` 中的 echo 过滤。这样即使回显延迟到达也能被正确过滤。

3. **使用队列保存最近 N 帧发送记录**  
   不要只保留 `lastTxFrame` 一帧。维护一个最近 8~16 帧的发送队列，并给每条记录加时间戳或序列号，避免连续发送时前面帧的回显被误判为 RX。

4. **给回显帧添加序列号/标记位过滤**  
   如果协议允许，在发送帧中携带一个递增的 EchoID 或 Sequence 字节，回显时原样带回，按序列号过滤而不是按数据内容过滤，避免请求-响应同帧被误杀。

5. **严格区分标准帧和扩展帧的 ID 掩码**  
   标准帧：`canId = rawId & 0x7FF`；扩展帧：`canId = rawId & 0x1FFFFFFF`。

6. **在 UI 中增加“显示回显”开关**  
   如果业务上需要保留发送记录，建议把 TX 回显显示在 TX 列表而不是 RX 列表，并用不同颜色标识，而不是直接丢弃。

---

## 五、结论

当前“发送回显仍显示”最可能的原因是：

> **代码假设回显帧没有 TIMESTAMP，而实际固件返回的回显帧可能包含 TIMESTAMP，导致 `decodeFrames()` 中的 echo 比较位置错误，回显被误判为普通 RX 帧。**

叠加因素：
- `drain(epMsgIn, 50)` 只能拦截 50ms 内到达的回显，延迟回显会进入后续 read；
- `lastTxFrame` 只保留一帧，连续发送时无法匹配前面帧的回显；
- 固件回显的 `SL` 字节可能与发送帧不一致（如 bit7 被置位）。

建议用户先通过 Logcat 抓一次发送后的原始 USB 字节，确认回显帧格式是否含 TIMESTAMP，即可定位根因。
