package com.smalleryuan.pcan.device;
import com.smalleryuan.pcan.device.TPCANMsg;

/**
 * Represents a CAN frame sent/received via the PCAN-Basic API.
 *
 * <p>This is a simplified version of the upstream {@code TPCANMsg}
 * Java type. It is intentionally a plain data container so that UI
 * code can easily format its contents.</p>
 */
public class TPCANMsg {
    public int id;
    public boolean isExtended;
    public boolean isRtr;
    public int dlc;
    public byte[] data;
    public long timestampUs;

    public TPCANMsg() {
        this.data = new byte[8];
    }

    public TPCANMsg(int id, boolean isExtended, byte[] payload) {
        this.id = id;
        this.isExtended = isExtended;
        this.isRtr = false;
        this.dlc = payload != null ? payload.length : 0;
        this.data = new byte[Math.max(8, this.dlc)];
        if (payload != null) {
            System.arraycopy(payload, 0, this.data, 0, payload.length);
        }
    }
}
