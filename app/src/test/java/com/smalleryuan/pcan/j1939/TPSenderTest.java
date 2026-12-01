package com.smalleryuan.pcan.j1939;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.smalleryuan.pcan.device.CANFrame;

import org.junit.Test;

import java.util.List;

/**
 * TP 发送侧流控状态机测试：RTS 起始、CTS 全量/分段授权、EOM 完成、Abort 失败、
 * CTS 超时重发 RTS（一次）后失败、EOM 超时标"无应答"、异源帧忽略。
 */
public class TPSenderTest {

    private static final int PGN = 0xFECA;
    private static final int P = 6;
    private static final int MY_SA = 0xF0; // 本机（发送方）SA
    private static final int PEER = 0x17;  // 对端 DA

    private final TPSender sender = TPSender.getInstance();

    /** 20 字节测试载荷（0x01..0x14）→ 3 个 TP.DT 包 */
    private static byte[] testPayload() {
        byte[] payload = new byte[20];
        for (int i = 0; i < 20; i++) payload[i] = (byte) (i + 1);
        return payload;
    }

    /** 对端发往本机的 TP.CM 帧数据 */
    private static byte[] cm(int ctrl, int b1, int b2, int b3) {
        return new byte[]{(byte) ctrl, (byte) b1, (byte) b2, (byte) b3, (byte) 0xFF,
                (byte) (PGN & 0xFF), (byte) ((PGN >>> 8) & 0xFF), (byte) ((PGN >>> 16) & 0xFF)};
    }

    /** 对端发往本机的 TP.CM 帧 CAN ID：DA=本机SA，SA=对端 */
    private static int cmId() {
        return J1939Encoder.buildCanId(P, J1939Encoder.PGN_TP_CM, MY_SA, PEER);
    }

    @Test
    public void start_invalidPayloadRejected() {
        long now = 1000;
        assertTrue(sender.start(P, PGN, PEER, MY_SA, new byte[8], now).isEmpty());
        assertTrue(sender.start(P, PGN, PEER, MY_SA, new byte[1786], now).isEmpty());
        assertTrue(sender.start(P, PGN, 0xFF, MY_SA, testPayload(), now).isEmpty());
        assertTrue(sender.start(P, PGN, 0x00, MY_SA, testPayload(), now).isEmpty());
    }

    @Test
    public void start_sendsRtsAndWaitsCts() {
        long now = 1000;
        List<CANFrame> frames = sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        assertEquals(1, frames.size());
        // P=6, PF=0xEC, DA=0x17, SA=0xF0
        assertEquals(J1939Encoder.buildCanId(P, J1939Encoder.PGN_TP_CM, PEER, MY_SA),
                frames.get(0).id);
        byte[] cm = frames.get(0).data;
        assertEquals(0x10, cm[0] & 0xFF);            // RTS
        assertEquals(20, cm[1] & 0xFF);              // 总字节数低字节
        assertEquals(0, cm[2] & 0xFF);               // 总字节数高字节
        assertEquals(3, cm[3] & 0xFF);               // 总包数
        assertEquals(0xFF, cm[4] & 0xFF);
        assertEquals(0xCA, cm[5] & 0xFF);            // PGN 小端
        assertEquals(0xFE, cm[6] & 0xFF);
        assertEquals(0x00, cm[7] & 0xFF);
        assertEquals(TPSender.State.WAIT_CTS, sender.getState());
    }

    @Test
    public void ctsFullAuthorizationSendsAllDt() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        List<CANFrame> dts = sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 50);
        assertNotNull(dts);
        assertEquals(3, dts.size());
        int dtId = J1939Encoder.buildCanId(P, J1939Encoder.PGN_TP_DT, PEER, MY_SA);
        for (int i = 0; i < 3; i++) {
            assertEquals(dtId, dts.get(i).id);
            assertEquals(i + 1, dts.get(i).data[0] & 0xFF); // 包序号
        }
        // 包 1：载荷 0x01..0x07
        for (int i = 0; i < 7; i++) assertEquals(i + 1, dts.get(0).data[i + 1] & 0xFF);
        // 包 2：载荷 0x08..0x0E
        for (int i = 0; i < 7; i++) assertEquals(8 + i, dts.get(1).data[i + 1] & 0xFF);
        // 包 3：载荷 0x0F..0x14（6 字节）+ 0xFF 补齐
        for (int i = 0; i < 6; i++) assertEquals(15 + i, dts.get(2).data[i + 1] & 0xFF);
        assertEquals(0xFF, dts.get(2).data[7] & 0xFF);
        // 全部 DT 发出 → 等待 EOM
        assertEquals(TPSender.State.WAIT_EOM, sender.getState());
    }

    @Test
    public void ctsPartialSegmentWaitsNextCts() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        // 第一段：仅授权包 1
        List<CANFrame> seg1 = sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 1, 1, 0xFF), 8, now + 50);
        assertNotNull(seg1);
        assertEquals(1, seg1.size());
        assertEquals(1, seg1.get(0).data[0] & 0xFF);
        assertEquals(TPSender.State.WAIT_CTS, sender.getState());
        // 第二段：授权包 2~3
        List<CANFrame> seg2 = sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 2, 2, 0xFF), 8, now + 100);
        assertNotNull(seg2);
        assertEquals(2, seg2.size());
        assertEquals(2, seg2.get(0).data[0] & 0xFF);
        assertEquals(3, seg2.get(1).data[0] & 0xFF);
        assertEquals(TPSender.State.WAIT_EOM, sender.getState());
    }

    @Test
    public void ctsHoldNotReadyIgnored() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        // count=0xFF 表示对端未准备好，继续等待且不产出帧
        assertNull(sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 0xFF, 1, 0xFF), 8, now + 50));
        assertEquals(TPSender.State.WAIT_CTS, sender.getState());
    }

    @Test
    public void eomCompletesSession() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 50);
        List<CANFrame> out = sender.feed(cmId(), cm(TPSender.TP_CM_EOM, 20, 3, 0xFF), 8, now + 100);
        assertNull(out);
        assertEquals(TPSender.State.DONE, sender.getState());
        assertTrue(sender.getMessage().contains("完成"));
    }

    @Test
    public void abortFailsSession() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        sender.feed(cmId(), cm(TPSender.TP_CM_ABORT, 0, 0, 0), 8, now + 50);
        assertEquals(TPSender.State.FAILED, sender.getState());
        assertTrue(sender.getMessage().contains("Abort"));
    }

    @Test
    public void ctsTimeoutRetriesRtsOnceThenFails() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        // 200ms 无 CTS → 重发 RTS
        List<CANFrame> retry = sender.checkTimeout(now + TPSender.CTS_TIMEOUT_MS + 50);
        assertNotNull(retry);
        assertEquals(1, retry.size());
        assertEquals(0x10, retry.get(0).data[0] & 0xFF); // RTS
        assertEquals(TPSender.State.WAIT_CTS, sender.getState());
        // 再超时 → 失败
        List<CANFrame> out = sender.checkTimeout(now + 2 * (TPSender.CTS_TIMEOUT_MS + 50));
        assertNull(out);
        assertEquals(TPSender.State.FAILED, sender.getState());
        assertTrue(sender.getMessage().contains("CTS"));
    }

    @Test
    public void eomTimeoutMarksNoAnswer() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 50);
        // WAIT_EOM 超时前不触发
        assertNull(sender.checkTimeout(now + 200));
        assertEquals(TPSender.State.WAIT_EOM, sender.getState());
        // 1s 无 EOM → 标"无应答"完成
        assertNull(sender.checkTimeout(now + 50 + TPSender.EOM_TIMEOUT_MS + 50));
        assertEquals(TPSender.State.DONE, sender.getState());
        assertTrue(sender.getMessage().contains("无应答"));
    }

    @Test
    public void ignoresForeignFrames() {
        long now = 1000;
        sender.start(P, PGN, PEER, MY_SA, testPayload(), now);
        // PGN 不匹配的 TP.CM
        byte[] otherPgn = {(byte) 0x11, 1, 1, (byte) 0xFF, (byte) 0xFF, 0x00, (byte) 0xF9, 0x01};
        assertNull(sender.feed(cmId(), otherPgn, 8, now + 50));
        // 目标不是本机（DA=0x01 而非 MY_SA）
        int foreignDa = J1939Encoder.buildCanId(P, J1939Encoder.PGN_TP_CM, 0x01, PEER);
        assertNull(sender.feed(foreignDa, cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 50));
        // 来源不是会话对端（SA=0x30 而非 PEER）
        int foreignSa = J1939Encoder.buildCanId(P, J1939Encoder.PGN_TP_CM, MY_SA, 0x30);
        assertNull(sender.feed(foreignSa, cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 50));
        // 状态未被破坏，仍能正常完成 CTS 授权
        List<CANFrame> dts = sender.feed(cmId(), cm(TPSender.TP_CM_CTS, 3, 1, 0xFF), 8, now + 60);
        assertNotNull(dts);
        assertEquals(3, dts.size());
    }
}
