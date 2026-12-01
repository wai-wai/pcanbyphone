package com.smalleryuan.pcan.j1939;

import com.smalleryuan.pcan.device.CANFrame;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import com.smalleryuan.pcan.ui.MainActivity;
import com.smalleryuan.pcan.ui.SendActivity;

/**
 * SAE J1939-21 TP 发送侧状态机（RTS/CTS 流控，点对点多包发送）。
 *
 * 流程：start() 发 RTS → 等待对端 CTS(0x11) → 按授权段（包数+起始包号）发 TP.DT
 * → 若未发完继续等下一个 CTS → 全部发完后等待 EOM(0x13) → 完成。
 * 对端 Abort(0xFF) → 失败；WAIT_CTS 超时 200ms 重发 RTS 一次，再超时 → 失败；
 * 全部 DT 发出后 WAIT_EOM 超时 1s → 标记"无应答"完成。
 *
 * 纯 Java，单例；帧写出与超时调度由调用方（MainActivity/SendActivity）负责。
 */
public final class TPSender {

    private static final TPSender INSTANCE = new TPSender();

    public static TPSender getInstance() {
        return INSTANCE;
    }

    private TPSender() {
    }

    public enum State {
        IDLE,      // 空闲
        WAIT_CTS,  // 已发 RTS（或 DT 段），等待对端 CTS
        WAIT_EOM,  // 全部 DT 已发出，等待 EOM 确认
        DONE,      // 传输完成
        FAILED     // 传输失败（超时/中止）
    }

    /** 状态变更回调（UI 状态展示用），回调在调用方线程触发 */
    public interface Listener {
        void onState(State state, String message);
    }

    public static final int TP_CM_CTS = 0x11;
    public static final int TP_CM_EOM = 0x13;
    public static final int TP_CM_ABORT = 0xFF;
    /** 等待 CTS 超时（重发 RTS 一次后再超时则失败） */
    public static final long CTS_TIMEOUT_MS = 200;
    /** 全部 DT 发出后等待 EOM 的超时（超时标"无应答"） */
    public static final long EOM_TIMEOUT_MS = 1000;

    private State state = State.IDLE;
    private String message = "";
    private volatile Listener listener;

    private int priority;
    private int pgn;
    private int da;
    private int mySa;
    private int totalLen;
    private int totalPackets;
    private int packetsSent;
    private int rtsRetries;
    private byte[] payload;
    private long ctsDeadlineMs;
    private long eomDeadlineMs;

    public void setListener(Listener l) {
        this.listener = l;
    }

    private void setState(State s, String msg) {
        this.state = s;
        this.message = msg;
        Listener l = listener;
        if (l != null) {
            try {
                l.onState(s, msg);
            } catch (Exception ignored) {
            }
        }
    }

    public synchronized State getState() {
        return state;
    }

    public synchronized String getMessage() {
        return message;
    }

    public synchronized void reset() {
        setState(State.IDLE, "");
        payload = null;
    }

    /**
     * 启动 RTS 会话（仅用于载荷 > 8 字节）。
     * @return 待发帧（单个 RTS 宣告帧）；载荷非法返回空列表
     */
    public synchronized List<CANFrame> start(int priority, int pgn, int da, int mySa,
                                             byte[] payload, long nowMs) {
        if (payload == null || payload.length <= 8 || payload.length > J1939Encoder.BAM_MAX_PAYLOAD) {
            return new ArrayList<>();
        }
        if (da <= 0 || da >= 0xFF) {
            return new ArrayList<>();
        }
        this.priority = priority & 0x7;
        this.pgn = pgn;
        this.da = da & 0xFF;
        this.mySa = mySa & 0xFF;
        this.payload = payload.clone();
        this.totalLen = payload.length;
        this.totalPackets = (totalLen + 6) / 7;
        this.packetsSent = 0;
        this.rtsRetries = 0;
        this.ctsDeadlineMs = nowMs + CTS_TIMEOUT_MS;
        setState(State.WAIT_CTS, "已发RTS，等待CTS");

        List<CANFrame> out = new ArrayList<>();
        byte[] cm = new byte[8];
        cm[0] = J1939Encoder.TP_CM_RTS;
        J1939Encoder.fillCmForSender(cm, totalLen, totalPackets, pgn);
        out.add(new CANFrame(J1939Encoder.buildCanId(this.priority, J1939Encoder.PGN_TP_CM,
                this.da, this.mySa), true, cm));
        return out;
    }

    /**
     * 喂入接收帧：仅处理指向本机 SA、来自会话对端的 TP.CM（CTS/EOM/Abort）。
     * @return 待发帧（授权段的 TP.DT 序列）；无待发帧返回 null
     */
    public synchronized List<CANFrame> feed(int canId, byte[] data, int dlc, long nowMs) {
        if (state != State.WAIT_CTS && state != State.WAIT_EOM) return null;
        if (data == null || dlc < 8) return null;
        J1939Decoder.Info info = J1939Decoder.decode(canId);
        if (info.pgn != J1939Encoder.PGN_TP_CM) return null;
        if (!info.pdu1 || info.pduSpecific != mySa) return null; // 不发给本机
        if (info.sa != da) return null;                          // 非会话对端

        int ctrl = data[0] & 0xFF;
        int cmPgn = (data[5] & 0xFF) | (data[6] & 0xFF) << 8 | (data[7] & 0xFF) << 16;
        if (cmPgn != pgn) return null;

        if (ctrl == TP_CM_CTS) {
            if (state != State.WAIT_CTS) return null;
            int count = data[1] & 0xFF;
            int start = data[2] & 0xFF;
            if (count == 0xFF || count == 0) {
                // 对端"尚未准备好"（CTS 保留段），继续等待
                ctsDeadlineMs = nowMs + CTS_TIMEOUT_MS;
                return null;
            }
            int end = Math.min(start + count - 1, totalPackets);
            if (start < 1 || start > totalPackets || end < start) return null;
            List<CANFrame> dts = buildDtFrames(start, end);
            packetsSent = end;
            if (packetsSent >= totalPackets) {
                eomDeadlineMs = nowMs + EOM_TIMEOUT_MS;
                setState(State.WAIT_EOM, "已发全部DT，等待EOM");
            } else {
                ctsDeadlineMs = nowMs + CTS_TIMEOUT_MS;
                setState(State.WAIT_CTS, "已发DT " + packetsSent + "/" + totalPackets + "，等待CTS");
            }
            return dts;
        }
        if (ctrl == TP_CM_EOM) {
            setState(State.DONE, "传输完成（" + totalLen + "字节）");
            return null;
        }
        if (ctrl == TP_CM_ABORT) {
            setState(State.FAILED, "对端中止传输（Abort）");
            return null;
        }
        return null;
    }

    /**
     * 超时检查（调用方周期性调用）。
     * @return 超时重发的 RTS 帧；无重发返回 null
     */
    public synchronized List<CANFrame> checkTimeout(long nowMs) {
        if (state == State.WAIT_CTS && nowMs >= ctsDeadlineMs) {
            if (rtsRetries < 1) {
                rtsRetries++;
                ctsDeadlineMs = nowMs + CTS_TIMEOUT_MS;
                setState(State.WAIT_CTS, "等待CTS超时，重发RTS");
                List<CANFrame> out = new ArrayList<>();
                byte[] cm = new byte[8];
                cm[0] = J1939Encoder.TP_CM_RTS;
                J1939Encoder.fillCmForSender(cm, totalLen, totalPackets, pgn);
                out.add(new CANFrame(J1939Encoder.buildCanId(priority, J1939Encoder.PGN_TP_CM,
                        da, mySa), true, cm));
                return out;
            }
            setState(State.FAILED, "等待CTS超时");
            return null;
        }
        if (state == State.WAIT_EOM && nowMs >= eomDeadlineMs) {
            setState(State.DONE, "传输完成（无应答，EOM超时）");
        }
        return null;
    }

    /** 生成授权段 [startPacket, endPacket] 的 TP.DT 帧序列（序号 1 起，尾帧 0xFF 补齐） */
    private List<CANFrame> buildDtFrames(int startPacket, int endPacket) {
        List<CANFrame> out = new ArrayList<>();
        for (int seq = startPacket; seq <= endPacket; seq++) {
            int offset = (seq - 1) * 7;
            int n = Math.min(7, totalLen - offset);
            byte[] dt = new byte[8];
            Arrays.fill(dt, (byte) 0xFF);
            System.arraycopy(payload, offset, dt, 1, n);
            dt[0] = (byte) seq;
            out.add(new CANFrame(J1939Encoder.buildCanId(priority, J1939Encoder.PGN_TP_DT,
                    da, mySa), true, dt));
        }
        return out;
    }
}
