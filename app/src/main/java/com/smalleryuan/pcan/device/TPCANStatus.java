package com.smalleryuan.pcan.device;
import com.smalleryuan.pcan.device.TPCANStatus;

/**
 * PCAN-Basic API status / error codes.
 *
 * <p>These mirror the values declared in the upstream PCAN-Basic.h
 * header so that user code written against the desktop PCAN-Basic
 * Java bindings can be reused on Android with minimal changes.</p>
 */
public final class TPCANStatus {
    private TPCANStatus() {}

    public static final int PCAN_ERROR_OK           = 0x00000;
    public static final int PCAN_ERROR_XMTFULL      = 0x00001;
    public static final int PCAN_ERROR_OVERRUN      = 0x00002;
    public static final int PCAN_ERROR_BUSLIGHT     = 0x00004;
    public static final int PCAN_ERROR_BUSHEAVY     = 0x00008;
    public static final int PCAN_ERROR_BUSOFF       = 0x00010;
    public static final int PCAN_ERROR_QRCVEMPTY    = 0x00020;
    public static final int PCAN_ERROR_QOVERRUN     = 0x00040;
    public static final int PCAN_ERROR_QXMTFULL     = 0x00080;
    public static final int PCAN_ERROR_REGTEST      = 0x00100;
    public static final int PCAN_ERROR_NODRIVER     = 0x00200;
    public static final int PCAN_ERROR_HWINUSE      = 0x00400;
    public static final int PCAN_ERROR_NETINUSE     = 0x00800;
    public static final int PCAN_ERROR_ILLHW        = 0x01400;
    public static final int PCAN_ERROR_ILLNET       = 0x01800;
    public static final int PCAN_ERROR_ILLCLIENT    = 0x01C00;
    public static final int PCAN_ERROR_RESOURCE     = 0x02000;
    public static final int PCAN_ERROR_ILLPARAMTYPE = 0x04000;
    public static final int PCAN_ERROR_ILLPARAMVAL  = 0x08000;
    public static final int PCAN_ERROR_UNKNOWN      = 0x10000;
    public static final int PCAN_ERROR_ILLDATA      = 0x20000;
    public static final int PCAN_ERROR_ILLMODE      = 0x80000;
    public static final int PCAN_ERROR_CAUTION      = 0x2000000;
    public static final int PCAN_ERROR_INITIALIZE   = 0x4000000;
    public static final int PCAN_ERROR_ILLOPERATION = 0x8000000;

    public static String toString(int code) {
        switch (code) {
            case PCAN_ERROR_OK:           return "PCAN_ERROR_OK";
            case PCAN_ERROR_XMTFULL:      return "PCAN_ERROR_XMTFULL";
            case PCAN_ERROR_OVERRUN:      return "PCAN_ERROR_OVERRUN";
            case PCAN_ERROR_BUSLIGHT:     return "PCAN_ERROR_BUSLIGHT";
            case PCAN_ERROR_BUSHEAVY:     return "PCAN_ERROR_BUSHEAVY";
            case PCAN_ERROR_BUSOFF:       return "PCAN_ERROR_BUSOFF";
            case PCAN_ERROR_QRCVEMPTY:    return "PCAN_ERROR_QRCVEMPTY";
            case PCAN_ERROR_QOVERRUN:     return "PCAN_ERROR_QOVERRUN";
            case PCAN_ERROR_QXMTFULL:     return "PCAN_ERROR_QXMTFULL";
            case PCAN_ERROR_REGTEST:      return "PCAN_ERROR_REGTEST";
            case PCAN_ERROR_NODRIVER:     return "PCAN_ERROR_NODRIVER";
            case PCAN_ERROR_HWINUSE:      return "PCAN_ERROR_HWINUSE";
            case PCAN_ERROR_NETINUSE:     return "PCAN_ERROR_NETINUSE";
            case PCAN_ERROR_ILLHW:        return "PCAN_ERROR_ILLHW";
            case PCAN_ERROR_ILLNET:       return "PCAN_ERROR_ILLNET";
            case PCAN_ERROR_ILLCLIENT:    return "PCAN_ERROR_ILLCLIENT";
            case PCAN_ERROR_RESOURCE:     return "PCAN_ERROR_RESOURCE";
            case PCAN_ERROR_ILLPARAMTYPE: return "PCAN_ERROR_ILLPARAMTYPE";
            case PCAN_ERROR_ILLPARAMVAL:  return "PCAN_ERROR_ILLPARAMVAL";
            case PCAN_ERROR_UNKNOWN:      return "PCAN_ERROR_UNKNOWN";
            case PCAN_ERROR_ILLDATA:      return "PCAN_ERROR_ILLDATA";
            case PCAN_ERROR_ILLMODE:      return "PCAN_ERROR_ILLMODE";
            case PCAN_ERROR_INITIALIZE:   return "PCAN_ERROR_INITIALIZE";
            case PCAN_ERROR_ILLOPERATION: return "PCAN_ERROR_ILLOPERATION";
            default: return "PCAN_ERROR(0x" + Integer.toHexString(code) + ")";
        }
    }
}
