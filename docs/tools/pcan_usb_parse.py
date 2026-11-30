#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
pcan_usb_parse.py - 解析 PEAK PCAN-USB 系列设备上行数据流，输出 CAN 帧。

对齐的源码：peak-linux-driver-9.3.3
  driver/src/pcan_usb.c            classic 协议（pcan_usb_decode_msgs / encode）
  driver/src/pcan_usbpro.c         PCAN-USB-Pro 记录流
  driver/src/pcanfd_usb.c +
  driver/src/pcanfd_core_user.c    uCAN / USB-FD 消息流

用法：
  # 直接给十六进制（一个 URB 的内容即可，可以带空格/换行/偏移）
  python pcan_usb_parse.py --proto classic --hex "02 02 08 60 24 2B 1A 11 22 33 44 55 66 77 88"

  # 从文件读（usbmon/Wireshark 复制出来的 hex dump 都行，会自动清洗）
  python pcan_usb_parse.py --proto classic --file usbmon.txt

  # 自测（不需要硬件）
  python pcan_usb_parse.py --self-test

  # 输出 JSON，便于二次处理
  python pcan_usb_parse.py --proto fd --hex "..." --json

注意：
  * classic 协议必须按 64 字节切包（--packet-size，默认 64），不能把整个 URB 当连续流。
  * classic 的帧时间戳只在收到 Function=4 的同步记录后才有绝对意义；
    在此之前记录只有原始 tick（tick16），ts_us 为 null。
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass, field, asdict
from typing import List, Optional

# ---------------------------------------------------------------- 常量
# classic: driver/src/pcan_usb.c:83-99
STLN_WITH_TIMESTAMP = 0x80
STLN_INTERNAL_DATA = 0x40
STLN_EXTENDED_ID = 0x20
STLN_RTR = 0x10
STLN_DATA_LENGTH = 0x0F

PCAN_USB_ECHO_ID = 0x80

# 状态位 driver/src/pcan_usb.c:90-97
STATUS_BITS = [
    (0x01, "XMT_BUFFER_FULL"), (0x02, "CAN_RECEIVE_OVERRUN"),
    (0x04, "BUS_LIGHT"), (0x08, "BUS_HEAVY"),
    (0x10, "BUS_OFF"), (0x20, "QUEUE_RECEIVE_EMPTY"),
    (0x40, "QUEUE_OVERRUN"), (0x80, "QUEUE_XMT_FULL"),
]

TS_SCALE_MUL = 42667       # driver/src/pcan_usb.c:115
TS_SCALE_DIV = 1000
TS_TICK_US = 42.6667       # 1 tick ≈ 42.6667 µs
TS_PERIOD_TICK = (1_000_000 * TS_SCALE_DIV) // TS_SCALE_MUL   # ≈23437 ticks ≈1.05 s

# PCAN-USB-Pro 记录长度表 driver/src/pcan_usbpro.c:132-236 / pcan_usbpro_fw.h:148-185
USBPRO_REC_SIZE = {
    0x80: 20, 0x81: 16, 0x82: 12, 0x83: 12,      # CAN RX 8/4/0/RTR
    0x84: 12, 0x85: 12, 0x86: 8,                 # status/err, calibration ts, busload
    0x41: 20, 0x42: 16, 0x43: 12,                # CAN TX 8/4/0
}

# driver/src/pcan_usbpro.c:74-78
USBPRO_FLAG_RTR = 0x01
USBPRO_FLAG_EXT = 0x02
USBPRO_FLAG_SR = 0x04
USBPRO_FLAG_SS = 0x08
USBPRO_FLAG_ECHO = 0x80

# uCAN 消息类型 driver/src/pcanfd_core_user.h:46-50, pcanfd_usb_fw.h:83-94
CANFD_MSG_CAN_RX = 0x0001
CANFD_MSG_ERROR = 0x0002
CANFD_MSG_STATUS = 0x0003
CANFD_MSG_BUSLOAD = 0x0004
CANFD_USB_MSG_CALIBRATION = 0x0100
CANFD_USB_MSG_OVERRUN = 0x0101

# driver/src/pcanfd_core_user.h:242-249
FD_FLAG_RTR = 0x01
FD_FLAG_EXT_ID = 0x02
FD_FLAG_HW_SRR = 0x04
FD_FLAG_SINGLE_SHOT = 0x08
FD_FLAG_EXT_DATA_LEN = 0x10
FD_FLAG_BITRATE_SWITCH = 0x20
FD_FLAG_ESI = 0x40
FD_FLAG_API_SRR = 0x80

# CAN(-FD) DLC -> 字节数（FD 的 9..15 是 12/16/20/24/32/48/64）
DLC_TO_LEN = [0, 1, 2, 3, 4, 5, 6, 7, 8, 12, 16, 20, 24, 32, 48, 64]


class ParseError(Exception):
    pass


# ---------------------------------------------------------------- 结果对象
@dataclass
class Frame:
    kind: str = "can"              # can | status | status_bits | busload | error | calib | overrun | unknown
    channel: int = 0
    ts_us: Optional[int] = None    # 重建后的 µs（无同步时会话内为 None）
    tick16: Optional[int] = None   # 原始 16 位 tick
    can_id: Optional[int] = None
    ext: bool = False
    rtr: bool = False
    dlc: int = 0
    data: bytes = b""
    echo_id: Optional[int] = None
    flags: List[str] = field(default_factory=list)
    detail: str = ""

    def to_dict(self):
        d = asdict(self)
        d["data"] = " ".join(f"{b:02X}" for b in self.data)
        return d

    def pretty(self, idx: int) -> str:
        t = f"ts={self.ts_us:>12}" if self.ts_us is not None else "ts=         ?"
        if self.kind == "can":
            kind = "EXT" if self.ext else "STD"
            idw = f"0x{self.can_id:08X}" if self.ext else f"0x{self.can_id:03X}"
            dat = " ".join(f"{b:02X}" for b in self.data)
            extra = ""
            if self.rtr:
                extra += " RTR"
            if self.echo_id is not None:
                extra += f" ECHO(id={self.echo_id})"
            if self.flags:
                extra += " [" + ",".join(self.flags) + "]"
            return f"[{idx:03d}] CAN{self.channel + 1}  {t}  ID={idw:<10} {kind} DLC={self.dlc}  {dat}{extra}"
        # 非 CAN
        body = " ".join(f"{b:02X}" for b in self.data)
        return f"[{idx:03d}] {self.kind.upper():<10} ch={self.channel} {t}  {self.detail} {body}".rstrip()


# ---------------------------------------------------------------- classic
class ClassicParser:
    """PCAN-USB (IPEH-002021/002022) 记录流解析，对应 pcan_usb_decode_msgs()。"""

    def __init__(self, take_echo_byte: bool = True):
        self.take_echo_byte = take_echo_byte
        self.sync_init = False
        self.sync_low = 0
        self.sync_high = 0
        self.packets = 0
        self.skipped = 0

    # ---- 16 位 tick -> 32 位 -> µs（pcan_usb.c:210-313）
    def _ticks_to_us(self, w16: int) -> Optional[int]:
        if not self.sync_init:
            return None
        count = self.sync_high << 16
        if w16 < self.sync_low:
            if (self.sync_low - w16) >= (3 * TS_PERIOD_TICK) // 2:
                count += 0x10000
        else:
            if (w16 - self.sync_low) >= (3 * TS_PERIOD_TICK) // 2:
                count -= 0x10000
                if count < 0:
                    count = 0
        count += w16
        return count * TS_SCALE_MUL // TS_SCALE_DIV

    def _sync(self, w16: int):
        """Function=4 同步记录（pcan_usb_sync_times）。"""
        if self.sync_init and w16 < self.sync_low:
            self.sync_high += 1
        self.sync_init = True
        self.sync_low = w16

    def parse_packet(self, buf: bytes, channel_hint: int = 0) -> List[Frame]:
        """解析一个 64 字节（或最后一个短包）的消息包。"""
        if len(buf) < 2:
            raise ParseError("包长度 < 2")
        self.packets += 1
        prefix, count = buf[0], buf[1]
        p = 2
        out: List[Frame] = []
        word = 0             # 本包 16 位 tick 基准（首条记录设定）
        ts_seen = False

        for i in range(count):
            if p >= len(buf):
                raise ParseError(f"第 {i + 1}/{count} 条记录越界（包被截断），prefix=0x{prefix:02X}")
            sl = buf[p]
            p += 1
            ln = sl & STLN_DATA_LENGTH

            # ---------------- CAN 数据帧 ----------------
            if not (sl & STLN_INTERNAL_DATA):
                ext = bool(sl & STLN_EXTENDED_ID)
                raw = 0
                if ext:
                    if p + 4 > len(buf):
                        raise ParseError(f"记录 {i + 1}: 扩展 ID 越界")
                    raw = int.from_bytes(buf[p:p + 4], "little")
                    p += 4
                    can_id = raw >> 3
                    can_id &= 0x1FFFFFFF
                else:
                    if p + 2 > len(buf):
                        raise ParseError(f"记录 {i + 1}: 标准 ID 越界")
                    raw = int.from_bytes(buf[p:p + 2], "little")
                    p += 2
                    can_id = raw >> 5
                    can_id &= 0x7FF
                srr = bool(raw & 0x01)
                at = bool(raw & 0x02)

                # 时间戳：包内首条 2 字节，其余 1 字节（pcan_usb.c:1095-1112）
                if not ts_seen:
                    if p + 2 > len(buf):
                        raise ParseError(f"记录 {i + 1}: 时间戳越界")
                    word = int.from_bytes(buf[p:p + 2], "little")
                    p += 2
                    ts_seen = True
                    tick = word
                else:
                    if p >= len(buf):
                        raise ParseError(f"记录 {i + 1}: 8 位时间戳越界")
                    v8 = buf[p]
                    p += 1
                    tick = (word & 0xFF00) | v8
                    if tick <= word:
                        tick += 0x100

                if sl & STLN_RTR:
                    data = b""
                else:
                    chunk = buf[p:p + ln]
                    if len(chunk) < ln:
                        raise ParseError(f"记录 {i + 1}: 数据区越界 (需要 {ln} 字节)")
                    p += ln
                    data = chunk[:8]      # 驱动只保留前 8 字节，但游标按 ln 推进

                echo_id = None
                if srr and self.take_echo_byte:
                    if p >= len(buf):
                        raise ParseError(f"记录 {i + 1}: SR 尾字节越界")
                    b = buf[p]
                    p += 1
                    if b & PCAN_USB_ECHO_ID:
                        echo_id = b & 0x7F

                fl = []
                if srr:
                    fl.append("SLF")
                if at:
                    fl.append("SS")           # 单次发送
                out.append(Frame(kind="can", channel=channel_hint, ts_us=self._ticks_to_us(tick),
                                 tick16=tick, can_id=can_id, ext=ext,
                                 rtr=bool(sl & STLN_RTR), dlc=ln, data=data,
                                 echo_id=echo_id, flags=fl))
                continue

            # ---------------- 内部状态记录 ----------------
            if p + 2 > len(buf):
                raise ParseError(f"记录 {i + 1}: Function/Number 越界")
            func = buf[p]
            num = buf[p + 1]
            p += 2

            tick = None
            if sl & STLN_WITH_TIMESTAMP:
                if not ts_seen:
                    if p + 2 > len(buf):
                        raise ParseError(f"记录 {i + 1}: 状态记录时间戳越界")
                    word = int.from_bytes(buf[p:p + 2], "little")
                    p += 2
                    ts_seen = True
                    tick = word
                else:
                    v8 = buf[p]
                    p += 1
                    tick = (word & 0xFF00) | v8
                    if tick <= word:
                        tick += 0x100

            payload = bytes(buf[p:p + ln])
            if len(payload) < ln:
                raise ParseError(f"记录 {i + 1}: 状态载荷越界 (需要 {ln} 字节)")
            p += ln
            ts_us = self._ticks_to_us(tick) if tick is not None else None

            if func == 1:                     # 总线状态/错误标志
                names = [n for bit, n in STATUS_BITS if num & bit]
                kind = "status_bits" if names else "status"
                out.append(Frame(kind=kind, channel=channel_hint, ts_us=ts_us, tick16=tick,
                                 detail="|".join(names) if names else f"number=0x{num:02X}",
                                 data=payload))
            elif func == 2:                   # 模拟量：固定读 2 字节
                if p - 2 + ln < len(buf) and ln < 2:
                    pass
                out.append(Frame(kind="status", channel=channel_hint, ts_us=ts_us,
                                 detail=f"analog num={num}", data=payload))
            elif func == 3:                   # 总线负载
                out.append(Frame(kind="busload", channel=channel_hint, ts_us=ts_us,
                                 detail=f"bus_load={payload[0] if payload else '?'}",
                                 data=payload))
            elif func == 4:                   # 时间戳同步：载荷 2 字节为 16 位 tick
                if len(payload) < 2:
                    raise ParseError(f"记录 {i + 1}: 同步记录缺 tick 字")
                sync_word = int.from_bytes(payload[0:2], "little")
                self._sync(sync_word)
                out.append(Frame(kind="calib", channel=channel_hint,
                                 ts_us=self._ticks_to_us(sync_word), tick16=sync_word,
                                 detail=f"sync tick16=0x{sync_word:04X} "
                                        f"high={self.sync_high}"))
            elif func == 5:                   # 错误帧
                ecc = payload[0] if len(payload) > 0 else 0
                rxerr = payload[1] if len(payload) > 1 else 0
                txerr = payload[2] if len(payload) > 2 else 0
                dot = ""
                if num == 0x80:
                    dot = (f"ECC=0x{ecc:02X} type={ecc >> 6} code={ecc & 0x1F} dir={'RX' if ecc & 0x20 else 'TX'}")
                elif num == 0x00:
                    dot = "counters decreasing"
                out.append(Frame(kind="error", channel=channel_hint, ts_us=ts_us,
                                 detail=f"{dot} RXERR={rxerr} TXERR={txerr}",
                                 data=payload))
            else:
                # 未知 function：驱动直接判失步、整包丢弃（pcan_usb.c:1339-1351）
                self.skipped += 1
                raise ParseError(f"未知状态 function={func}（驱动会丢弃整包），已解析 {len(out)} 条")

        return out


# ---------------------------------------------------------------- USB-Pro
class ProParser:
    """PCAN-USB-Pro，对应 pcan_usbpro_msg_decode()。"""

    def __init__(self):
        self.frag = b""     # 跨包残留的记录字节

    def _rec_len(self, t: int) -> int:
        return USBPRO_REC_SIZE.get(t, -1)

    def parse_urb(self, buf: bytes) -> List[Frame]:
        out: List[Frame] = []
        if self.frag:
            buf = self.frag + buf
            self.frag = b""
        if len(buf) < 4:
            self.frag = buf
            return out

        count = int.from_bytes(buf[0:2], "little")   # 只有低 16 位是记录数
        p = 4
        for i in range(count):
            if p >= len(buf):
                self.frag = buf[p:]
                break
            t = buf[p]
            sz = self._rec_len(t)
            if sz <= 0:
                raise ParseError(f"记录 {i + 1}: 未知 data_type 0x{t:02X}（驱动会停止解析）")
            if p + sz > len(buf):
                self.frag = buf[p:]
                break
            r = buf[p:p + sz]
            p += sz

            if t in (0x80, 0x81, 0x82, 0x83):
                client = r[1]
                flags = r[2]
                ln = r[3]
                ts32 = int.from_bytes(r[4:8], "little")
                can_id = int.from_bytes(r[8:12], "little")
                n = ln if t != 0x83 else 0
                data = r[12:12 + min(n, 8)]
                ext = bool(flags & USBPRO_FLAG_EXT)
                if not ext:
                    can_id &= 0x7FF
                else:
                    can_id &= 0x1FFFFFFF
                fl = []
                if flags & USBPRO_FLAG_SR:
                    fl.append("SR")
                if flags & USBPRO_FLAG_SS:
                    fl.append("SS")
                out.append(Frame(kind="can", ts_us=ts32, can_id=can_id, ext=ext,
                                 rtr=bool(flags & USBPRO_FLAG_RTR), dlc=ln, data=data,
                                 echo_id=client if flags & USBPRO_FLAG_ECHO else None,
                                 flags=fl, detail=f"client={client}"))
            elif t == 0x84:
                ch = r[1] & 0x0F
                st = int.from_bytes(r[2:4], "little")
                ts = int.from_bytes(r[4:8], "little")
                ef = int.from_bytes(r[8:12], "little")
                out.append(Frame(kind="error", channel=ch, ts_us=ts,
                                 detail=f"status=0x{st:04X} err_frame=0x{ef:08X}"))
            elif t == 0x86:
                ch = r[1] & 0x0F
                bl = int.from_bytes(r[2:4], "little")
                ts = int.from_bytes(r[4:8], "little")
                out.append(Frame(kind="busload", channel=ch, ts_us=ts, detail=f"bus_load={bl}"))
            elif t == 0x85:
                ts64 = int.from_bytes(r[4:12], "little")
                out.append(Frame(kind="calib", ts_us=ts64 & 0xFFFFFFFFFFFFFFFF,
                                 detail=f"calibration ts64={ts64}"))
            else:   # TX 记录：抓上行时基本见不到
                out.append(Frame(kind="unknown", detail=f"tx record 0x{t:02X}"))
        return out


# ---------------------------------------------------------------- USB-FD / uCAN
class FdParser:
    """uCAN 消息流，对应 ucan_handle_msgs_buffer()。"""

    def __init__(self):
        self.frag = b""

    def parse_urb(self, buf: bytes) -> List[Frame]:
        out: List[Frame] = []
        if self.frag:
            buf = self.frag + buf
            self.frag = b""
        p = 0
        while p + 4 <= len(buf):
            size = int.from_bytes(buf[p:p + 2], "little")
            typ = int.from_bytes(buf[p + 2:p + 4], "little")
            if size == 0:
                break                         # 列表结束
            if size < 4:
                raise ParseError(f"非法 size={size}")
            if p + size > len(buf):
                self.frag = buf[p:]
                break
            msg = buf[p:p + size]
            p += size
            out.extend(self._handle(typ, msg))
        if p < len(buf) and not self.frag:
            self.frag = buf[p:]
        return out

    def _handle(self, typ: int, msg: bytes) -> List[Frame]:
        if typ == CANFD_MSG_CAN_RX:
            ts_low = int.from_bytes(msg[4:8], "little")
            ts_high = int.from_bytes(msg[8:12], "little")
            ts64 = ts_low | (ts_high << 32)
            tag_low = int.from_bytes(msg[12:16], "little")
            channel_dlc = msg[20]
            client = msg[21]
            flags = int.from_bytes(msg[22:24], "little")
            can_id = int.from_bytes(msg[24:28], "little")
            ch = channel_dlc & 0x0F
            dlc = channel_dlc >> 4
            n = DLC_TO_LEN[dlc] if dlc < 16 else 0
            data = msg[28:28 + n]
            ext = bool(flags & FD_FLAG_EXT_ID)
            fl = []
            if flags & FD_FLAG_EXT_DATA_LEN:
                fl.append("EDL")
            if flags & FD_FLAG_BITRATE_SWITCH:
                fl.append("BRS")
            if flags & FD_FLAG_ESI:
                fl.append("ESI")
            if flags & FD_FLAG_HW_SRR:
                fl.append("HW-SRR")
            return [Frame(kind="can", channel=ch, ts_us=ts64,
                          can_id=can_id & (0x1FFFFFFF if ext else 0x7FF),
                          ext=ext, rtr=bool(flags & FD_FLAG_RTR), dlc=dlc,
                          data=data,
                          echo_id=(client if flags & FD_FLAG_API_SRR else None),
                          flags=fl, detail=f"tag={tag_low}")]
        if typ == CANFD_MSG_ERROR:
            return [Frame(kind="error", channel=msg[4] & 0x0F if len(msg) > 4 else 0,
                          ts_us=(int.from_bytes(msg[8:12], "little") |
                                 (int.from_bytes(msg[12:16], "little") << 32))
                          if len(msg) >= 16 else None,
                          detail=f"type msg len={len(msg)}")]
        if typ == CANFD_MSG_STATUS:
            return [Frame(kind="status", detail=f"status msg len={len(msg)}")]
        if typ == CANFD_MSG_BUSLOAD:
            return [Frame(kind="busload", detail=f"busload msg len={len(msg)}")]
        if typ == CANFD_USB_MSG_CALIBRATION:
            ts64 = int.from_bytes(msg[4:12], "little")
            return [Frame(kind="calib", ts_us=ts64, detail=f"calibration ts64={ts64}")]
        if typ == CANFD_USB_MSG_OVERRUN:
            return [Frame(kind="overrun", channel=msg[4] & 0x0F if len(msg) > 4 else 0)]
        return [Frame(kind="unknown", detail=f"type=0x{typ:04X} size={len(msg)}")]


# ---------------------------------------------------------------- 输入清洗
_HEXTOKEN = re.compile(r"^[0-9A-Fa-f]{2}$")
_CAPTURE = re.compile(r"#pkt\s+(\d+)\s+len=(\d+)\s*\n([^\n#]*)")


def load_capture(text: str):
    """解析 '#pkt N len=M' 形式的抓包文件，返回 [(序号, len, 字节)]。"""
    out = []
    for m in _CAPTURE.finditer(text):
        idx, ln = int(m.group(1)), int(m.group(2))
        b = bytes(int(x, 16) for x in re.findall(r"\b[0-9A-Fa-f]{2}\b", m.group(3)))
        out.append((idx, ln, b[:ln]))
    return out


def clean_hex(text: str) -> bytes:
    """兼容 '02 02 08…'、'020208…'、usbmon 的 '0000: …' 行、带注释的 dump。"""
    out: List[int] = []
    for line in text.splitlines():
        line = line.split("#", 1)[0].strip()
        if not line:
            continue
        # 去掉行首偏移/编号：'00000000:' '0000:' '1:'
        line = re.sub(r"^[0-9A-Fa-f]+:\s*", "", line)
        # 去掉 usbmon 里可能出现的时间戳/设备号字段
        line = re.sub(r"^<[^>]*>", "", line)
        for tok in line.replace(",", " ").split():
            if _HEXTOKEN.match(tok):
                out.append(int(tok, 16))
            elif re.fullmatch(r"[0-9A-Fa-f]+", tok) and len(tok) % 2 == 0:
                for k in range(0, len(tok), 2):
                    out.append(int(tok[k:k + 2], 16))
    return bytes(out)


# ---------------------------------------------------------------- 主流程
def parse_blocks(blocks, proto: str, channel: int = 0, take_echo: bool = True):
    """按抓包文件给出的包边界逐包解析（比按 64 字节盲切更稳）。"""
    frames: List[Frame] = []
    for proto_ in (proto,):
        pass
    if proto == "classic":
        c = ClassicParser(take_echo_byte=take_echo)
        for idx, _ln, b in blocks:
            try:
                frames.extend(c.parse_packet(b, channel))
            except ParseError as e:
                frames.append(Frame(kind="unknown", detail=f"pkt{idx}: {e}"))
    elif proto == "pro":
        p = ProParser()
        for idx, _ln, b in blocks:
            try:
                frames.extend(p.parse_urb(b))
            except ParseError as e:
                frames.append(Frame(kind="unknown", detail=f"pkt{idx}: {e}"))
    elif proto == "fd":
        f = FdParser()
        for idx, _ln, b in blocks:
            try:
                frames.extend(f.parse_urb(b))
            except ParseError as e:
                frames.append(Frame(kind="unknown", detail=f"pkt{idx}: {e}"))
    else:
        raise ValueError(f"未知 proto: {proto}")
    return frames


def print_stats(frames: List[Frame]):
    import collections
    kinds = collections.Counter(f.kind for f in frames)
    print("# 事件类型:", dict(kinds))
    cans = [f for f in frames if f.kind == "can"]
    if not cans:
        return
    print(f"# CAN 帧 {len(cans)}  标准 {sum(1 for f in cans if not f.ext)}  "
          f"扩展 {sum(1 for f in cans if f.ext)}  RTR {sum(1 for f in cans if f.rtr)}")
    print("# DLC 分布:", dict(collections.Counter(f.dlc for f in cans)))
    print("# ID 分布:", ", ".join(f"0x{x:X}×{n}" for x, n in
                                  collections.Counter(f.can_id for f in cans).most_common(12)))
    ts = [f.ts_us for f in cans if f.ts_us is not None]
    if ts:
        print(f"# 时间跨度 {ts[-1] - ts[0]} µs，平均 {len(cans) / max(1e-9, (ts[-1] - ts[0]) / 1e6):.1f} 帧/s")


def parse_stream(data: bytes, proto: str, packet_size: int = 64,
                 take_echo: bool = True, channel: int = 0):
    frames: List[Frame] = []
    if proto == "classic":
        c = ClassicParser(take_echo_byte=take_echo)
        for off in range(0, len(data), packet_size):
            chunk = data[off:off + packet_size]
            if not chunk:
                break
            try:
                frames.extend(c.parse_packet(chunk, channel))
            except ParseError as e:
                frames.append(Frame(kind="unknown", detail=f"包@0x{off:X} 解析失败: {e}"))
    elif proto == "pro":
        frames = ProParser().parse_urb(data)
    elif proto == "fd":
        frames = FdParser().parse_urb(data)
    else:
        raise ValueError(f"未知 proto: {proto}")
    return frames


# ---------------------------------------------------------------- 自测
def _build_classic_packet() -> bytes:
    body = bytes([
        0x02, 0x02,                                  # prefix, count=2
        0x08, 0x60, 0x24, 0x2B, 0x1A,                # SL,ID(0x123),TS16
        0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88,
        0x83, 0xC0, 0x8A, 0x10, 0xAA, 0xBB, 0xCC,    # SL,ID(0x456),TS8,data3
    ])
    return body + b"\x00" * (64 - len(body))


def self_test() -> int:
    fails = 0

    def check(cond, msg):
        nonlocal fails
        if cond:
            print(f"  PASS  {msg}")
        else:
            print(f"  FAIL  {msg}")
            fails += 1

    print("== classic: 文档示例 ==")
    f = parse_stream(_build_classic_packet(), "classic")
    check(len(f) == 2, f"帧数={len(f)}，期望 2")
    check(f[0].can_id == 0x123 and f[0].data == bytes.fromhex("1122334455667788"),
          f"帧1 ID=0x{f[0].can_id:X} data={f[0].data.hex()}")
    check(f[0].tick16 == 0x1A2B, f"帧1 tick16=0x{f[0].tick16:04X}，期望 0x1A2B")
    check(f[1].can_id == 0x456 and f[1].dlc == 3 and f[1].data == b"\xAA\xBB\xCC",
          f"帧2 ID=0x{f[1].can_id:X} DLC={f[1].dlc}")
    check(f[1].tick16 == 0x1B10, f"帧2 tick16=0x{f[1].tick16:04X}，期望 0x1B10（8 位进位）")

    print("== classic: 扩展帧 + RTR + ECHO ==")
    pkt = bytearray(64)
    pkt[0], pkt[1] = 0x02, 2
    p = 2
    # 扩展帧: SL=0x20|0x08, ID=(0x12345<<3)|1(SRR), TS16, 8 data, echo byte
    pkt[p] = 0x28; p += 1
    raw = (0x12345 << 3) | 0x01
    pkt[p:p + 4] = raw.to_bytes(4, "little"); p += 4
    pkt[p:p + 2] = (0x0100).to_bytes(2, "little"); p += 2
    pkt[p:p + 8] = bytes([0xA0, 1, 2, 3, 4, 5, 6, 0xA8]); p += 8
    pkt[p] = 0x80 | 0x33; p += 1
    # RTR 帧: SL=0x10|0x02, ID=0x321<<5, TS8
    pkt[p] = 0x12; p += 1
    pkt[p:p + 2] = ((0x321 << 5)).to_bytes(2, "little"); p += 2
    pkt[p] = 0x05; p += 1
    f = parse_stream(bytes(pkt), "classic")
    check(len(f) == 2, f"帧数={len(f)}")
    check(f[0].ext and f[0].can_id == 0x12345, f"扩展 ID=0x{f[0].can_id:X}")
    check(f[0].echo_id == 0x33 and "SLF" in f[0].flags, f"echo_id={f[0].echo_id}")
    check(f[1].rtr and f[1].can_id == 0x321 and f[1].data == b"", f"RTR ID=0x{f[1].can_id:X}")

    print("== classic: 状态记录 + 同步记录 16 位回绕 ==")
    pkt = bytearray(64)
    pkt[0], pkt[1] = 0x02, 3
    p = 2
    pkt[p] = 0xC0; p += 1                    # internal + TS, len 0
    pkt[p] = 1; p += 1                       # Function=1
    pkt[p] = 0x08; p += 1                    # BUS_HEAVY
    pkt[p:p + 2] = (0x1234).to_bytes(2, "little"); p += 2
    pkt[p] = 0x42; p += 1                    # internal + len 2, 无 TS
    pkt[p] = 4; p += 1                       # Function=4 sync
    pkt[p] = 0; p += 1
    pkt[p:p + 2] = (0x1234).to_bytes(2, "little"); p += 2
    pkt[p] = 0x42; p += 1
    pkt[p] = 4; p += 1
    pkt[p] = 0; p += 1
    pkt[p:p + 2] = (0x0010).to_bytes(2, "little"); p += 2   # 回绕
    f = parse_stream(bytes(pkt), "classic")
    check(f[0].kind == "status_bits" and "BUS_HEAVY" in f[0].detail, f"状态={f[0].detail}")
    check(f[2].kind == "calib" and f[2].detail.endswith("high=1"), f"同步={f[2].detail}")

    print("== USB-Pro: 一条 RX_8 记录 ==")
    rec = bytes([0x80, 0x00, 0x02, 0x08]) + (0x11223344).to_bytes(4, "little") \
        + (0x12345678).to_bytes(4, "little") + bytes(range(8))
    pro = (2).to_bytes(2, "little") + b"\x00\x00" + rec + bytes([0x86, 0x01]) + (500).to_bytes(2, "little") \
        + (7).to_bytes(4, "little")
    f = ProParser().parse_urb(pro)
    check(any(x.kind == "can" and x.can_id == 0x12345678 and x.ext and x.dlc == 8 for x in f),
          f"Pro CAN id=0x{f[0].can_id:X} ext={f[0].ext}")
    check(any(x.kind == "busload" and x.detail == "bus_load=500" for x in f), "Pro busload")

    print("== uCAN/FD: CAN_RX 2 字节 ==")
    payload = (0).to_bytes(4, "little") + (0x11).to_bytes(4, "little") \
        + (0).to_bytes(4, "little") + (0).to_bytes(4, "little") \
        + bytes([0x02 | (0x08 << 4), 0x05]) + (0x002).to_bytes(2, "little") \
        + (0x123).to_bytes(4, "little") + b"\xDE\xAD"
    # channel_dlc: ch=2, dlc=8  -> (0x08<<4)|0x02 = 0x82
    fd = (4 + len(payload)).to_bytes(2, "little") + (CANFD_MSG_CAN_RX).to_bytes(2, "little") + payload
    f = FdParser().parse_urb(fd)
    check(len(f) == 1 and f[0].kind == "can", f"FD 帧数={len(f)}")
    check(f[0].can_id == 0x123 and f[0].data == b"\xDE\xAD" and f[0].channel == 2,
          f"FD id=0x{f[0].can_id:X} ch={f[0].channel} data={f[0].data.hex()}")

    print()
    print("自测结果：" + ("全部通过" if fails == 0 else f"{fails} 项失败"))
    return 1 if fails else 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="PCAN-USB 上行数据流解析器")
    ap.add_argument("--proto", choices=["classic", "pro", "fd"], help="设备协议族")
    ap.add_argument("--hex", help="十六进制字符串")
    ap.add_argument("--file", help="十六进制 dump 文件（可用 - 表示 stdin）")
    ap.add_argument("--packet-size", type=int, default=64, help="classic 包大小（默认 64）")
    ap.add_argument("--channel", type=int, default=0, help="classic：通道号（默认 0）")
    ap.add_argument("--no-echo-byte", action="store_true", help="不消费 SR 尾字节")
    ap.add_argument("--json", action="store_true", help="输出 JSON")
    ap.add_argument("--stats", action="store_true", help="只打印统计摘要")
    ap.add_argument("--limit", type=int, default=0, help="最多打印前 N 条（0=全部）")
    ap.add_argument("--self-test", action="store_true", help="运行内置自测")
    args = ap.parse_args(argv)

    if args.self_test:
        return self_test()

    if not args.proto:
        ap.error("缺少 --proto（classic / pro / fd）")
    blocks = None
    if args.hex:
        raw = clean_hex(args.hex)
    elif args.file:
        text = sys.stdin.read() if args.file == "-" else open(args.file, "r",
                                                             encoding="utf-8",
                                                             errors="ignore").read()
        blocks = load_capture(text) or None
        raw = clean_hex(text)
    else:
        ap.error("需要 --hex 或 --file")

    if not raw and not blocks:
        ap.error("没有解析到任何十六进制字节")

    if blocks:
        frames = parse_blocks(blocks, args.proto, channel=args.channel,
                              take_echo=not args.no_echo_byte)
        src_desc = f"{len(blocks)} 个包（#pkt 格式）"
    else:
        frames = parse_stream(raw, args.proto, args.packet_size,
                              take_echo=not args.no_echo_byte, channel=args.channel)
        src_desc = f"{len(raw)} 字节"

    if args.json:
        print(json.dumps([f.to_dict() for f in frames], ensure_ascii=False, indent=2))
    else:
        print(f"# proto={args.proto}  输入 {src_desc}  解析出 {len(frames)} 条")
        if args.stats:
            print_stats(frames)
        show = frames if args.limit <= 0 else frames[:args.limit]
        for i, fr in enumerate(show):
            print(fr.pretty(i))
        if 0 < args.limit < len(frames):
            print(f"# ... 其余 {len(frames) - args.limit} 条已省略（--limit 0 可全打印）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
