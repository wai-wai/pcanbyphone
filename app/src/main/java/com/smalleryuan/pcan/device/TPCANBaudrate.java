package com.smalleryuan.pcan.device;
import com.smalleryuan.pcan.device.TPCANBaudrate;
import com.smalleryuan.pcan.device.PCANBasic;

/**
 * PCAN-Basic baud-rate codes. These match the upstream
 * {@code TPCANBaudrate} enum declared in {@code PCANBasic.h}.
 */
public final class TPCANBaudrate {
    private TPCANBaudrate() {}

    public static final int PCAN_BAUD_1M   = 0x0014;
    public static final int PCAN_BAUD_800K = 0x0016;
    public static final int PCAN_BAUD_500K = 0x001C;
    public static final int PCAN_BAUD_250K = 0x011C;
    public static final int PCAN_BAUD_125K = 0x031C;
    public static final int PCAN_BAUD_100K = 0x432F;
    public static final int PCAN_BAUD_95K  = 0xC34E;
    public static final int PCAN_BAUD_83K  = 0x852B;
    public static final int PCAN_BAUD_50K  = 0x472F;
    public static final int PCAN_BAUD_47K  = 0x1414;
    public static final int PCAN_BAUD_33K  = 0x8B2F;
    public static final int PCAN_BAUD_20K  = 0x532F;
    public static final int PCAN_BAUD_10K  = 0x672F;
    public static final int PCAN_BAUD_5K   = 0x7F7F;

    /** Return a human readable label (e.g. "500 kbps") for a known
     *  PCAN-Basic baud-rate code, or {@code null} otherwise. */
    public static String label(int code) {
        switch (code) {
            case PCAN_BAUD_1M:   return "1 Mbps";
            case PCAN_BAUD_800K: return "800 kbps";
            case PCAN_BAUD_500K: return "500 kbps";
            case PCAN_BAUD_250K: return "250 kbps";
            case PCAN_BAUD_125K: return "125 kbps";
            case PCAN_BAUD_100K: return "100 kbps";
            case PCAN_BAUD_95K:  return "95.2 kbps";
            case PCAN_BAUD_83K:  return "83.3 kbps";
            case PCAN_BAUD_50K:  return "50 kbps";
            case PCAN_BAUD_47K:  return "47.6 kbps";
            case PCAN_BAUD_33K:  return "33.3 kbps";
            case PCAN_BAUD_20K:  return "20 kbps";
            case PCAN_BAUD_10K:  return "10 kbps";
            case PCAN_BAUD_5K:   return "5 kbps";
            default: return null;
        }
    }

    /**
     * Convert a bitrate in Hz to a BTR0BTR1 code.
     * @return BTR0BTR1 code, or -1 if not supported
     */
    public static int bitrateFromHz(int hz) {
        switch (hz) {
            case 1000000: return PCAN_BAUD_1M;
            case  800000: return PCAN_BAUD_800K;
            case  500000: return PCAN_BAUD_500K;
            case  250000: return PCAN_BAUD_250K;
            case  125000: return PCAN_BAUD_125K;
            case  100000: return PCAN_BAUD_100K;
            case   95238: return PCAN_BAUD_95K;
            case   83333: return PCAN_BAUD_83K;
            case   50000: return PCAN_BAUD_50K;
            case   47619: return PCAN_BAUD_47K;
            case   33333: return PCAN_BAUD_33K;
            case   20000: return PCAN_BAUD_20K;
            case   10000: return PCAN_BAUD_10K;
            case    5000: return PCAN_BAUD_5K;
            default: return -1;
        }
    }
}
