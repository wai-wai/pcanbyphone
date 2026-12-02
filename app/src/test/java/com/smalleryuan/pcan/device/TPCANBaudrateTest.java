package com.smalleryuan.pcan.device;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * BTR0BTR1 档位表验证：TPCANBaudrate 14 档常量与 PCAN-Basic.h 官方值一致；
 * ZLG USBCAN-II 与 PCAN-USB 同为 SJA1000 兼容控制器，BTR 表设备无关
 * （500K=0x001C 已在 Windows USBPcap 抓包 + Android 真机双向实证）。
 */
public class TPCANBaudrateTest {

    @Test
    public void officialCodes_matchPcanBasicHeader() {
        // PCAN-Basic 4.x TPCANBaudrate 官方值
        assertEquals(0x0014, TPCANBaudrate.PCAN_BAUD_1M);
        assertEquals(0x0016, TPCANBaudrate.PCAN_BAUD_800K);
        assertEquals(0x001C, TPCANBaudrate.PCAN_BAUD_500K);
        assertEquals(0x011C, TPCANBaudrate.PCAN_BAUD_250K);
        assertEquals(0x031C, TPCANBaudrate.PCAN_BAUD_125K);
        assertEquals(0x432F, TPCANBaudrate.PCAN_BAUD_100K);
        assertEquals(0xC34E, TPCANBaudrate.PCAN_BAUD_95K);
        assertEquals(0x852B, TPCANBaudrate.PCAN_BAUD_83K);
        assertEquals(0x472F, TPCANBaudrate.PCAN_BAUD_50K);
        assertEquals(0x1414, TPCANBaudrate.PCAN_BAUD_47K);
        assertEquals(0x8B2F, TPCANBaudrate.PCAN_BAUD_33K);
        assertEquals(0x532F, TPCANBaudrate.PCAN_BAUD_20K);
        assertEquals(0x672F, TPCANBaudrate.PCAN_BAUD_10K);
        assertEquals(0x7F7F, TPCANBaudrate.PCAN_BAUD_5K);
    }

    @Test
    public void bitrateFromHz_coversAll14Rates() {
        int[] hz = {1_000_000, 800_000, 500_000, 250_000, 125_000, 100_000,
                95_238, 83_333, 50_000, 47_619, 33_333, 20_000, 10_000, 5_000};
        int[] codes = {TPCANBaudrate.PCAN_BAUD_1M, TPCANBaudrate.PCAN_BAUD_800K,
                TPCANBaudrate.PCAN_BAUD_500K, TPCANBaudrate.PCAN_BAUD_250K,
                TPCANBaudrate.PCAN_BAUD_125K, TPCANBaudrate.PCAN_BAUD_100K,
                TPCANBaudrate.PCAN_BAUD_95K, TPCANBaudrate.PCAN_BAUD_83K,
                TPCANBaudrate.PCAN_BAUD_50K, TPCANBaudrate.PCAN_BAUD_47K,
                TPCANBaudrate.PCAN_BAUD_33K, TPCANBaudrate.PCAN_BAUD_20K,
                TPCANBaudrate.PCAN_BAUD_10K, TPCANBaudrate.PCAN_BAUD_5K};
        for (int i = 0; i < hz.length; i++) {
            assertEquals("hz=" + hz[i], codes[i], TPCANBaudrate.bitrateFromHz(hz[i]));
        }
        assertEquals(-1, TPCANBaudrate.bitrateFromHz(123456)); // 未支持档位
    }

    @Test
    public void zlgEmpirical500k_matchesPcanTable() {
        // ZLG 实证（USBPcap + ZCANPro + Android 真机）：500K → 00 1C
        // 与 PCAN 表同值 → 上层 bitrateCode 无需换算直接喂 ZlgCommands.buildBaud
        int code = TPCANBaudrate.bitrateFromHz(500_000);
        assertEquals(0x001C, code);
        // buildBaud 拆字节顺序：BTR0=高字节 0x00, BTR1=低字节 0x1C
        assertEquals(0x00, (code >>> 8) & 0xFF);
        assertEquals(0x1C, code & 0xFF);
    }

    @Test
    public void label_returnsHumanReadable() {
        assertEquals("500 kbps", TPCANBaudrate.label(TPCANBaudrate.PCAN_BAUD_500K));
        assertEquals("1 Mbps", TPCANBaudrate.label(TPCANBaudrate.PCAN_BAUD_1M));
        assertEquals(null, TPCANBaudrate.label(0x1234)); // 未知代码
    }
}
