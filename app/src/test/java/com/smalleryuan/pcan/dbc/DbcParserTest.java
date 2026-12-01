package com.smalleryuan.pcan.dbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Map;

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

    // ---------------- MUX 多路复用 ----------------

    private static final String MUX_DBC =
            "BO_ 100 MuxMsg: 8 ECU1\n"
            + " SG_ MuxSelect M : 0|8@1+ (1,0) [0|2] \"\"  ECU2\n"
            + " SG_ Voltage m1 : 8|16@1+ (0.1,0) [0|1000] \"V\"  ECU2\n"
            + " SG_ Current m1 : 24|16@1+ (0.01,0) [0|600] \"A\"  ECU2\n"
            + " SG_ Temperature m2 : 8|16@1- (0.1,-40) [-40|200] \"degC\"  ECU2\n"
            + " SG_ Timestamp : 40|16@1+ (1,0) [0|65535] \"s\"  ECU2\n";

    @Test
    public void parseMuxSignals() {
        DbcParser.DbcFile file = DbcParser.parse(MUX_DBC);
        DbcParser.DbcMessage msg = file.find(100);
        assertEquals(5, msg.signals.size());
        DbcParser.DbcSignal mux = msg.signals.get("MuxSelect");
        assertNotNull(mux);
        assertTrue(mux.isMultiplexor);
        assertEquals(-1, mux.muxGroup);
        assertTrue(msg.signals.get("Voltage").muxGroup == 1);
        assertFalse(msg.signals.get("Voltage").isMultiplexor);
        assertTrue(msg.signals.get("Temperature").muxGroup == 2);
        // 普通信号
        assertTrue(msg.signals.get("Timestamp").muxGroup == -1);
        assertFalse(msg.signals.get("Timestamp").isMultiplexor);
    }

    @Test
    public void muxDecodingSelectsGroup() {
        DbcParser.DbcFile file = DbcParser.parse(MUX_DBC);
        DbcParser.DbcMessage msg = file.find(100);

        // MuxSelect=1 → 显示 m1 组（Voltage+Current），隐藏 m2 组（Temperature）
        byte[] data = new byte[8];
        data[0] = 1;
        data[1] = (byte) 0xF4; // Voltage raw=0x01F4=500 → 50.0V（低字节在前）
        data[2] = 0x01;
        data[3] = 0x10;        // Current raw=0x1010=4112 → 41.12A
        data[4] = 0x10;
        data[5] = 0x21;        // Timestamp raw=0x4321=17185
        data[6] = 0x43;
        String text = DbcParser.decodeMessage(msg, data, 8, 10);
        assertTrue(text.contains("MuxSelect = 1"));
        assertTrue(text.contains("Voltage = 50 V"));
        assertTrue(text.contains("Current = 41.120 A"));
        assertFalse(text.contains("Temperature"));

        // MuxSelect=2 → 显示 m2 组（Temperature），隐藏 m1 组
        byte[] data2 = new byte[8];
        data2[0] = 2;
        data2[1] = (byte) 0xE2; // raw=0x02E2=738 → 738*0.1-40=33.8
        data2[2] = 0x02;
        text = DbcParser.decodeMessage(msg, data2, 8, 10);
        assertTrue(text.contains("MuxSelect = 2"));
        assertFalse(text.contains("Voltage"));
        assertFalse(text.contains("Current"));
        assertTrue(text.contains("Temperature = 33.800 degC"));
    }

    @Test
    public void muxUnknownGroupShowsOnlyCommonSignals() {
        DbcParser.DbcFile file = DbcParser.parse(MUX_DBC);
        DbcParser.DbcMessage msg = file.find(100);
        // MuxSelect=9 → 无对应分组，仅显示指示器 + 普通信号
        byte[] data = new byte[8];
        data[0] = 9;
        String text = DbcParser.decodeMessage(msg, data, 8, 10);
        assertTrue(text.contains("MuxSelect = 9"));
        assertFalse(text.contains("Voltage"));
        assertFalse(text.contains("Temperature"));
        assertTrue(text.contains("Timestamp = 0 s"));
    }

    // ---------------- VAL_ 值表 ----------------

    private static final String VAL_DBC =
            "BO_ 200 StateMsg: 8 ECU1\n"
            + " SG_ State : 0|8@1+ (1,0) [0|3] \"\"  ECU2\n"
            + " SG_ Level : 8|8@1- (1,0) [-2|2] \"\"  ECU2\n"
            + "\n"
            + "VAL_ 200 State 0 \"停止\" 1 \"运行\" 2 \"故障\" ;\n"
            + "VAL_ 200 Level -1 \"低\" 1 \"高\" ;\n"
            + "VAL_ 999 Unknown 0 \"不存在\" ;\n";

    @Test
    public void parseValueTable() {
        DbcParser.DbcFile file = DbcParser.parse(VAL_DBC);
        DbcParser.DbcMessage msg = file.find(200);
        DbcParser.DbcSignal state = msg.signals.get("State");
        assertEquals(3, state.valueTable.size());
        assertEquals("停止", state.valueTable.get(0L));
        assertEquals("运行", state.valueTable.get(1L));
        assertEquals("故障", state.valueTable.get(2L));
        // 负值
        DbcParser.DbcSignal level = msg.signals.get("Level");
        assertEquals("低", level.valueTable.get(-1L));
        assertEquals("高", level.valueTable.get(1L));
    }

    @Test
    public void valueTableInDecodedText() {
        DbcParser.DbcFile file = DbcParser.parse(VAL_DBC);
        DbcParser.DbcMessage msg = file.find(200);
        byte[] data = new byte[8];
        data[0] = 2;
        data[1] = (byte) 0xFF; // Level raw=-1
        String text = DbcParser.decodeMessage(msg, data, 8, 10);
        assertTrue(text.contains("State = 2 (故障)"));
        assertTrue(text.contains("Level = -1 (低)"));
        // 值表未覆盖的值不加文字
        byte[] data2 = new byte[8];
        data2[0] = 3;
        text = DbcParser.decodeMessage(msg, data2, 8, 10);
        assertTrue(text.contains("State = 3"));
        assertFalse(text.contains("(3)"));
    }

    @Test
    public void valueTableForUnknownSignalIgnored() {
        // VAL_ 指向不存在的报文/信号时不报错
        DbcParser.DbcFile file = DbcParser.parse(VAL_DBC);
        assertNull(file.find(999));
        assertEquals(0, file.find(200).signals.get("State").valueTable.size() - 3);
    }

    @Test
    public void signalOrderPreserved() {
        // LinkedHashMap 保持文件中的定义顺序
        DbcParser.DbcFile file = DbcParser.parse(MUX_DBC);
        String[] names = file.find(100).signals.keySet().toArray(new String[0]);
        assertEquals("MuxSelect", names[0]);
        assertEquals("Timestamp", names[names.length - 1]);
    }

    // ---------------- CM_ 注释 / VAL_TABLE_ / dlc=0 占位（j1939.dbc 摘录） ----------------

    private static String loadSample() throws Exception {
        try (java.io.InputStream in = DbcParserTest.class
                .getResourceAsStream("/sample_j1939_excerpt.dbc")) {
            java.util.Scanner sc = new java.util.Scanner(in, java.nio.charset.StandardCharsets.UTF_8)
                    .useDelimiter("\\A");
            return sc.hasNext() ? sc.next() : "";
        }
    }

    private static DbcParser.DbcFile parseSample() throws Exception {
        return DbcParser.parse(loadSample());
    }

    @Test
    public void placeholderDlcZeroSkipped() throws Exception {
        DbcParser.DbcFile file = parseSample();
        // VECTOR__INDEPENDENT_SIG_MSG（dlc=0）跳过，不产生 id=0 假报文
        assertEquals(2, file.messages.size());
        assertNull(file.find(0));
        assertNotNull(file.find((int) (2365480958L & 0x1FFFFFFFL)));
    }

    @Test
    public void messageCommentSingleAndMultiLine() throws Exception {
        DbcParser.DbcFile file = parseSample();
        DbcParser.DbcMessage gpm13 = file.find((int) (2365480958L & 0x1FFFFFFFL));
        assertTrue(gpm13.comment.contains("vehicle's acceleration"));
        assertTrue(gpm13.comment.contains("vertical axes"));
        assertFalse(gpm13.comment.contains(";"));
        assertFalse(gpm13.comment.contains("\n"));
    }

    @Test
    public void signalCommentMultiLineJoined() throws Exception {
        DbcParser.DbcFile file = parseSample();
        DbcParser.DbcSignal speed = file.find((int) (2365480958L & 0x1FFFFFFFL)).signals.get("EngineSpeed");
        assertEquals("Actual engine speed which is calculated over a minimum crankshaft angle "
                + "of 720 degrees divided by the number of cylinders.", speed.comment);
    }

    @Test
    public void escapedQuoteUnescapedInComment() throws Exception {
        DbcParser.DbcFile file = parseSample();
        DbcParser.DbcSignal sig = file.find((int) (2561212158L & 0x1FFFFFFFL)).signals.get("TextDisplayIndex");
        assertTrue(sig.comment.contains("\"Text Display Instructions\""));
        assertFalse(sig.comment.contains("\\\""));
    }

    @Test
    public void commentBlockSwallowingKeywordLines() throws Exception {
        DbcParser.DbcFile file = parseSample();
        // 多行注释内部含 "BO_ 999999999 FAKE: ..." 行，不得被误解析为报文
        assertNull(file.find((int) (999999999L & 0x1FFFFFFFL)));
        assertEquals(2, file.messages.size());
        DbcParser.DbcMessage tdi1 = file.find((int) (2561212158L & 0x1FFFFFFFL));
        assertTrue(tdi1.comment.contains("looks like a keyword"));
        assertTrue(tdi1.comment.contains("FAKE"));
    }

    @Test
    public void valTableNamedParsed() throws Exception {
        DbcParser.DbcFile file = parseSample();
        Map<Long, String> fmi = file.namedTables.get("FMI");
        assertNotNull(fmi);
        assertEquals("Not available", fmi.get(31L));
        assertEquals("Ok  No Fault", fmi.get(0L));
        // 信号级 VAL_ 不受影响
        DbcParser.DbcSignal torque = file.find((int) (2365480958L & 0x1FFFFFFFL)).signals.get("EngineTorqueMode");
        assertEquals("Remote accelerator", torque.valueTable.get(11L));
    }
}
