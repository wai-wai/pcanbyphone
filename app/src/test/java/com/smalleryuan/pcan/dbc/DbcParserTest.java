package com.smalleryuan.pcan.dbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DbcParserTest {

    private static final String SAMPLE_DBC =
            "VERSION \"\"\n"
            + "\n"
            + "NS_ :\n"
            + "    NS_DESC_\n"
            + "\n"
            + "BS_:\n"
            + "\n"
            + "BU_: ECU1 ECU2\n"
            + "\n"
            + "BO_ 2364539904 EEC1: 8 ECU1\n"
            + " SG_ EngineSpeed : 24|16@1+ (0.125,0) [0|8031.875] \"rpm\"  ECU2\n"
            + " SG_ TorqueActual : 48|16@1- (1,-32000) [-32000|32000] \"%\"  ECU2\n"
            + " SG_ Flags1 : 32|8@1+ (1,0) [0|255] \"\"  ECU2\n"
            + " SG_ BigEndian : 7|16@0+ (1,0) [0|65535] \"\"  ECU2\n"
            + "\n"
            + "BO_ 256 VehSpeed: 8 ECU2\n"
            + " SG_ Speed : 0|16@1+ (0.01,0) [0|655.35] \"km/h\"  ECU1\n"
            + "\n";

    @Test
    public void parseMessages() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        assertEquals(2, file.messages.size());
        // 2364539904 = 0x8CF00400 → extended, id=0x0CF00400
        DbcParser.DbcMessage eec1 = file.find(0x0CF00400);
        assertNotNull(eec1);
        assertTrue(eec1.extended);
        assertEquals("EEC1", eec1.name);
        assertEquals(8, eec1.dlc);
        assertEquals(4, eec1.signals.size());
        // 标准帧
        DbcParser.DbcMessage veh = file.find(256);
        assertNotNull(veh);
        assertTrue(!veh.extended);
    }

    @Test
    public void intelSignalDecoding() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcMessage eec1 = file.find(0x0CF00400);
        // EngineSpeed: 24|16@1+ factor 0.125 → bytes3-4 小端 0x2710=10000 → 1250rpm
        DbcParser.DbcSignal speed = eec1.signals.get("EngineSpeed");
        byte[] data = new byte[8];
        data[3] = 0x10;
        data[4] = 0x27;
        assertEquals(10000, DbcParser.extractRaw(data, 8, speed));
        assertEquals(1250.0, DbcParser.extractPhysical(data, 8, speed), 1e-9);
        assertEquals("EngineSpeed = 1250 rpm", DbcParser.decodeSignal(data, 8, speed));
    }

    @Test
    public void signedSignalDecoding() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcMessage eec1 = file.find(0x0CF00400);
        DbcParser.DbcSignal torque = eec1.signals.get("TorqueActual");
        // 48|16@1- raw=100 → 100*1 + (-32000) = -31900
        byte[] data = new byte[8];
        data[6] = 100;
        assertEquals(100, DbcParser.extractRaw(data, 8, torque));
        assertEquals(-31900.0, DbcParser.extractPhysical(data, 8, torque), 1e-9);
        // 负数符号扩展：raw=0xFFFF → -1
        data[6] = (byte) 0xFF;
        data[7] = (byte) 0xFF;
        assertEquals(-1, DbcParser.extractRaw(data, 8, torque));
    }

    @Test
    public void motorolaSignalDecoding() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcMessage eec1 = file.find(0x0CF00400);
        // BigEndian: 7|16@0+ → bytes0-1 大端
        DbcParser.DbcSignal be = eec1.signals.get("BigEndian");
        byte[] data = new byte[8];
        data[0] = 0x12;
        data[1] = 0x34;
        assertEquals(0x1234, DbcParser.extractRaw(data, 8, be));
    }

    @Test
    public void standardFrameDecoding() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcMessage veh = file.find(256);
        DbcParser.DbcSignal spd = veh.signals.get("Speed");
        // 0x2710 = 10000 → *0.01 = 100 km/h
        byte[] data = new byte[8];
        data[0] = 0x10;
        data[1] = 0x27;
        assertEquals(100.0, DbcParser.extractPhysical(data, 8, spd), 1e-9);
    }

    @Test
    public void decodeMessageMultiLine() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcMessage eec1 = file.find(0x0CF00400);
        byte[] data = new byte[8];
        data[3] = 0x10;
        data[4] = 0x27;
        String text = DbcParser.decodeMessage(eec1, data, 8, 10);
        assertTrue(text.contains("EngineSpeed = 1250 rpm"));
        assertTrue(text.contains("Flags1 = 39")); // byte4=0x27 与 EngineSpeed 低字节重叠
        assertTrue(text.split("\n").length >= 4);
    }

    @Test
    public void unknownIdReturnsNull() {
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        assertNull(file.find(0x123));
    }

    @Test
    public void malformedLinesSkipped() {
        String bad = "BO_ broken\n"
                + "BO_ 256 X: 8 ECU1\n"
                + " SG_ Bad : xx|16@1+ (1,0) \"\" ECU2\n"
                + " SG_ Good : 0|8@1+ (1,0) [0|255] \"m\" ECU2\n"
                + "garbage line\n";
        DbcParser.DbcFile file = DbcParser.parse(bad);
        assertEquals(1, file.messages.size());
        assertEquals(1, file.find(256).signals.size());
    }

    @Test
    public void formatPhysical() {
        assertEquals("1250", DbcParser.formatPhysical(1250.0));
        assertEquals("-30", DbcParser.formatPhysical(-30.0));
        assertEquals("0.125", DbcParser.formatPhysical(0.125));
    }

    @Test
    public void shortDataHandled() {
        // 数据不足（如 DLC 较小）时不越界，缺失位按 0
        DbcParser.DbcFile file = DbcParser.parse(SAMPLE_DBC);
        DbcParser.DbcSignal speed = file.find(0x0CF00400).signals.get("EngineSpeed");
        byte[] data = new byte[8];
        assertEquals(0, DbcParser.extractRaw(data, 4, speed));
    }
}
