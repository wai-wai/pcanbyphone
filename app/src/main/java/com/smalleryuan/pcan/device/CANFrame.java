package com.smalleryuan.pcan.device;
import com.smalleryuan.pcan.device.TPCANMsg;
import com.smalleryuan.pcan.device.CANFrame;

/**
 * CAN 帧数据类，替代 TPCANMsg 作为统一的帧表示。
 */
public class CANFrame {
    public int id;
    public boolean isExtended;
    public boolean isRtr;
    public int dlc;
    public byte[] data;
    public long timestampUs;  // 微秒
    /** 来源/目标通道（多通道设备：USBCAN-II ch0/ch1；单通道设备恒 0） */
    public int channel;

    public CANFrame() {
        this.data = new byte[8];
    }

    public CANFrame(int id, boolean isExtended, byte[] payload) {
        this.id = id;
        this.isExtended = isExtended;
        this.isRtr = false;
        this.dlc = payload != null ? payload.length : 0;
        this.data = new byte[Math.max(8, this.dlc)];
        if (payload != null) {
            System.arraycopy(payload, 0, this.data, 0, payload.length);
        }
    }

    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("[%s] ID=0x%X DLC=%d",
                isExtended ? "EXT" : "STD", id, dlc));
        if (isRtr) sb.append(" RTR");
        if (dlc > 0 && data != null) {
            sb.append(" data=");
            for (int i = 0; i < Math.min(dlc, data.length); i++) {
                sb.append(String.format("%02X", data[i] & 0xFF));
                if (i < dlc - 1) sb.append('.');
            }
        }
        return sb.toString();
    }

    /** 复制一份 */
    public CANFrame copy() {
        CANFrame c = new CANFrame();
        c.id = this.id;
        c.isExtended = this.isExtended;
        c.isRtr = this.isRtr;
        c.dlc = this.dlc;
        if (this.data != null) {
            c.data = new byte[this.data.length];
            System.arraycopy(this.data, 0, c.data, 0, this.data.length);
        }
        c.timestampUs = this.timestampUs;
        c.channel = this.channel;
        return c;
    }
}
